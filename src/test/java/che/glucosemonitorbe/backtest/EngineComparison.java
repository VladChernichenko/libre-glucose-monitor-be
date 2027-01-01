package che.glucosemonitorbe.backtest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Scores the Hovorka and empirical forecasts made at the same anchors against the CGM, and applies
 * the pass rule for keeping the empirical engine as the default. Pure arithmetic: no Spring, no
 * database, so the rule itself is unit-tested ({@code EngineComparisonTest}).
 *
 * <h3>The pass rule</h3>
 * The empirical engine stays the default only if, on the same anchors:
 * <ol>
 *   <li>at least {@value #MIN_SCORED_120} anchors are scored at +120 min for both engines
 *       (otherwise the result is INCONCLUSIVE);</li>
 *   <li>its mean absolute error at +60 and at +120 min is no more than {@value #MAE_MARGIN_MMOL}
 *       mmol/L (1.8 mg/dL) above Hovorka's;</li>
 *   <li>it misses no more lows than Hovorka: a low is any CGM value under {@value #LOW_MMOL} mmol/L
 *       in the {@value #LOW_WINDOW_MIN} min after the anchor, and a miss is a low the forecast does
 *       not show going under {@value #LOW_MMOL} in that window;</li>
 *   <li>its false lows (forecast under {@value #LOW_MMOL}, CGM never under it) are no more than
 *       Hovorka's plus the larger of 2 and 25% of Hovorka's.</li>
 * </ol>
 * Rules 3 and 4 are judged only when the CGM shows at least {@value #MIN_ACTUAL_LOWS} lows across
 * the anchors; with fewer, a set that passes rules 1-2 is INCONCLUSIVE, not PASS. A missed low is
 * the dangerous error, so it has no tolerance; a false low only costs an unneeded snack or alarm.
 */
final class EngineComparison {

    static final int[] HORIZONS = {30, 60, 120, 240};
    static final double LOW_MMOL = 3.9;
    static final int LOW_WINDOW_MIN = 120;
    static final int MIN_SCORED_120 = 50;
    static final double MAE_MARGIN_MMOL = 0.1;
    static final int MIN_ACTUAL_LOWS = 3;
    static final double MGDL_PER_MMOL = 18.0;

    /** Interpolation across a CGM gap longer than this gives no actual (as {@code EmpiricalTwinEngine}). */
    static final long MAX_GAP_MS = 50 * 60_000L;
    private static final int STEP_MIN = 5;

    enum Outcome { PASS, FAIL, INCONCLUSIVE }

    record Verdict(Outcome outcome, List<String> lines) {}

    /** The CGM trace, sorted, with linear interpolation between readings no more than 50 min apart. */
    static final class Cgm {
        private final long[] ms;
        private final double[] mmol;

        Cgm(long[] ms, double[] mmol) {
            this.ms = ms;
            this.mmol = mmol;
        }

        Double at(long t) {
            int lo = 0, hi = ms.length - 1;
            if (ms.length == 0 || t < ms[0] || t > ms[hi]) return null;
            while (hi - lo > 1) {
                int mid = (lo + hi) >>> 1;
                if (ms[mid] <= t) lo = mid; else hi = mid;
            }
            if (ms[lo] == t) return mmol[lo];
            if (ms[hi] == t) return mmol[hi];
            if (ms[hi] - ms[lo] > MAX_GAP_MS) return null;
            return mmol[lo] + (mmol[hi] - mmol[lo]) * (t - ms[lo]) / (double) (ms[hi] - ms[lo]);
        }
    }

    /** One engine's running score over the anchors of one set. */
    static final class EngineScore {
        final String name;
        final int[] n = new int[HORIZONS.length];
        final double[] absErr = new double[HORIZONS.length];
        final double[] err = new double[HORIZONS.length];
        int lowsCaught, lowsMissed, falseLows, quietAgreed;

        EngineScore(String name) {
            this.name = name;
        }

        double mae(int horizonMin) {
            int i = index(horizonMin);
            return n[i] == 0 ? Double.NaN : absErr[i] / n[i];
        }

        double bias(int horizonMin) {
            int i = index(horizonMin);
            return n[i] == 0 ? Double.NaN : err[i] / n[i];
        }

        int scored(int horizonMin) {
            return n[index(horizonMin)];
        }
    }

    private final String set;
    final EngineScore hovorka = new EngineScore("Hovorka");
    final EngineScore empirical = new EngineScore("Empirical");
    /** Per horizon: day -> list of (|Hovorka error| - |empirical error|), for the day-block bootstrap. */
    private final List<Map<String, List<Double>>> paired = new ArrayList<>();
    int anchors, actualLows, lowWindowsScored;

    EngineComparison(String set) {
        this.set = set;
        for (int ignored : HORIZONS) paired.add(new LinkedHashMap<>());
    }

    /**
     * Adds one anchor. Each path holds mmol/L at +5, +10, ... min (index = minute / 5; index 0, the
     * anchor itself, is ignored); a null entry is a point the engine did not produce.
     */
    void add(String day, long t0Ms, Double[] hovorkaPath, Double[] empiricalPath, Cgm cgm) {
        anchors++;
        for (int i = 0; i < HORIZONS.length; i++) {
            int h = HORIZONS[i];
            Double actual = cgm.at(t0Ms + h * 60_000L);
            Double hp = point(hovorkaPath, h), ep = point(empiricalPath, h);
            // Only anchors both engines and the CGM cover: the comparison stays paired.
            if (actual == null || hp == null || ep == null) continue;
            score(hovorka, i, hp, actual);
            score(empirical, i, ep, actual);
            paired.get(i).computeIfAbsent(day, d -> new ArrayList<>())
                    .add(Math.abs(hp - actual) - Math.abs(ep - actual));
        }
        Boolean actualLow = actualLowInWindow(t0Ms, cgm);
        if (actualLow == null) return;
        Boolean hovorkaLow = forecastLowInWindow(hovorkaPath), empiricalLow = forecastLowInWindow(empiricalPath);
        if (hovorkaLow == null || empiricalLow == null) return;
        lowWindowsScored++;
        if (actualLow) actualLows++;
        lows(hovorka, actualLow, hovorkaLow);
        lows(empirical, actualLow, empiricalLow);
    }

    private static void score(EngineScore s, int i, double predicted, double actual) {
        s.n[i]++;
        s.absErr[i] += Math.abs(predicted - actual);
        s.err[i] += predicted - actual;
    }

    private static void lows(EngineScore s, boolean actualLow, boolean forecastLow) {
        if (actualLow && forecastLow) s.lowsCaught++;
        else if (actualLow) s.lowsMissed++;
        else if (forecastLow) s.falseLows++;
        else s.quietAgreed++;
    }

    /** Whether the CGM went under the low line in the window; null if the CGM does not cover it every 5 min. */
    private static Boolean actualLowInWindow(long t0Ms, Cgm cgm) {
        boolean low = false;
        for (int m = STEP_MIN; m <= LOW_WINDOW_MIN; m += STEP_MIN) {
            Double v = cgm.at(t0Ms + m * 60_000L);
            if (v == null) return null;
            if (v < LOW_MMOL) low = true;
        }
        return low;
    }

    private static Boolean forecastLowInWindow(Double[] path) {
        boolean low = false;
        for (int m = STEP_MIN; m <= LOW_WINDOW_MIN; m += STEP_MIN) {
            Double v = point(path, m);
            if (v == null) return null;
            if (v < LOW_MMOL) low = true;
        }
        return low;
    }

    private static Double point(Double[] path, int minute) {
        int i = minute / STEP_MIN;
        return path == null || i >= path.length ? null : path[i];
    }

    private static int index(int horizonMin) {
        for (int i = 0; i < HORIZONS.length; i++) if (HORIZONS[i] == horizonMin) return i;
        throw new IllegalArgumentException("No horizon " + horizonMin);
    }

    /** The pass rule applied to this set. */
    Verdict verdict() {
        List<String> lines = new ArrayList<>();
        int n120 = Math.min(hovorka.scored(120), empirical.scored(120));
        if (n120 < MIN_SCORED_120) {
            lines.add(String.format("Rule 1 NOT MET: %d anchors scored at +120, need %d", n120, MIN_SCORED_120));
            return new Verdict(Outcome.INCONCLUSIVE, lines);
        }
        lines.add(String.format("Rule 1 met: %d anchors scored at +120", n120));
        boolean fail = false;
        for (int h : new int[]{60, 120}) {
            double he = hovorka.mae(h), ee = empirical.mae(h);
            boolean ok = ee <= he + MAE_MARGIN_MMOL + 1e-9;
            fail |= !ok;
            lines.add(String.format("Rule 2 %s at +%d: empirical MAE %.2f vs Hovorka %.2f mmol/L (allowed up to %.2f)",
                    ok ? "PASS" : "FAIL", h, ee, he, he + MAE_MARGIN_MMOL));
        }
        boolean lowsTested = actualLows >= MIN_ACTUAL_LOWS;
        if (!lowsTested) {
            lines.add(String.format("Rules 3-4 UNTESTED: only %d lows in %d windows, need %d",
                    actualLows, lowWindowsScored, MIN_ACTUAL_LOWS));
        } else {
            boolean ok3 = empirical.lowsMissed <= hovorka.lowsMissed;
            int allowed = hovorka.falseLows + Math.max(2, (int) Math.ceil(0.25 * hovorka.falseLows));
            boolean ok4 = empirical.falseLows <= allowed;
            fail |= !ok3 || !ok4;
            lines.add(String.format("Rule 3 %s: missed lows empirical %d vs Hovorka %d (of %d lows)",
                    ok3 ? "PASS" : "FAIL", empirical.lowsMissed, hovorka.lowsMissed, actualLows));
            lines.add(String.format("Rule 4 %s: false lows empirical %d vs Hovorka %d (allowed up to %d)",
                    ok4 ? "PASS" : "FAIL", empirical.falseLows, hovorka.falseLows, allowed));
        }
        Outcome outcome = fail ? Outcome.FAIL : lowsTested ? Outcome.PASS : Outcome.INCONCLUSIVE;
        return new Verdict(outcome, lines);
    }

    /**
     * The empirical engine stays default when the hourly set passes and the logged-moments set
     * does not fail; either set failing fails it.
     */
    static Outcome overall(Verdict hourly, Verdict logged) {
        if (hourly.outcome() == Outcome.FAIL || logged.outcome() == Outcome.FAIL) return Outcome.FAIL;
        if (hourly.outcome() == Outcome.PASS) return Outcome.PASS;
        return Outcome.INCONCLUSIVE;
    }

    /**
     * Mean of (|Hovorka error| - |empirical error|) at a horizon, with a 95% interval from a bootstrap
     * that resamples whole days (forecasts on one day share meals and overlap in time, so they are
     * not independent). Positive = the empirical engine was closer.
     */
    double[] pairedDifference(int horizonMin, int resamples, long seed) {
        Map<String, List<Double>> byDay = paired.get(index(horizonMin));
        List<List<Double>> days = new ArrayList<>(byDay.values());
        if (days.isEmpty()) return new double[]{Double.NaN, Double.NaN, Double.NaN};
        double mean = meanOf(days);
        Random rnd = new Random(seed);
        double[] boot = new double[resamples];
        for (int r = 0; r < resamples; r++) {
            List<List<Double>> sample = new ArrayList<>(days.size());
            for (int d = 0; d < days.size(); d++) sample.add(days.get(rnd.nextInt(days.size())));
            boot[r] = meanOf(sample);
        }
        java.util.Arrays.sort(boot);
        return new double[]{mean, boot[(int) (0.025 * (resamples - 1))], boot[(int) (0.975 * (resamples - 1))]};
    }

    private static double meanOf(List<List<Double>> days) {
        double sum = 0;
        int n = 0;
        for (List<Double> d : days) for (double v : d) { sum += v; n++; }
        return n == 0 ? Double.NaN : sum / n;
    }

    /** A plain-text report of this set: errors per horizon, lows, the paired difference and the verdict. */
    String report() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n==== %s: %d anchors ====%n", set, anchors));
        sb.append(String.format("%-10s %-8s %5s %14s %16s%n", "engine", "horizon", "n", "MAE mmol/L", "bias mmol/L"));
        for (EngineScore s : List.of(hovorka, empirical)) {
            for (int h : HORIZONS) {
                sb.append(String.format("%-10s +%-7d %5d %6.2f (%4.1f mg/dL) %+6.2f (%+5.1f mg/dL)%n", s.name, h,
                        s.scored(h), s.mae(h), s.mae(h) * MGDL_PER_MMOL, s.bias(h), s.bias(h) * MGDL_PER_MMOL));
            }
        }
        sb.append(String.format("Lows (CGM under %.1f within %d min): %d of %d windows%n",
                LOW_MMOL, LOW_WINDOW_MIN, actualLows, lowWindowsScored));
        for (EngineScore s : List.of(hovorka, empirical)) {
            sb.append(String.format("  %-10s caught %3d  missed %3d  false lows %3d%n",
                    s.name, s.lowsCaught, s.lowsMissed, s.falseLows));
        }
        for (int h : new int[]{60, 120}) {
            double[] d = pairedDifference(h, 2000, 20261225L);
            sb.append(String.format("Paired at +%d: Hovorka error minus empirical error %+.2f mmol/L"
                    + " (95%% day-bootstrap %+.2f to %+.2f); positive = empirical closer%n", h, d[0], d[1], d[2]));
        }
        Verdict v = verdict();
        sb.append("Verdict for this set: ").append(v.outcome()).append('\n');
        v.lines().forEach(l -> sb.append("  ").append(l).append('\n'));
        return sb.toString();
    }
}
