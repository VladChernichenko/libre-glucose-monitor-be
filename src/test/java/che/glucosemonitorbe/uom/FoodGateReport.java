package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.HeldOut;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;

import java.util.List;
import java.util.function.Predicate;

/**
 * Statistics and text of the gate C report ({@link T1dUomFoodResponseGateTest}): per subject, per repeated
 * dish, grouped rows and the three gate lines. Held-out errors are pooled over samples (as the learner's gate);
 * peak-height and time-to-peak errors are means over held-out meals.
 */
final class FoodGateReport {

    /** Line 1: MAE on held-out VAL meals of APPLIED dishes at least this much lower than the catalog's. */
    static final double MIN_GAIN = FoodResponseLearner.MIN_GAIN;
    /** Line 1 is judged only on at least this many scored VAL meals. */
    static final int MIN_VAL_MEALS = 3;
    /** Line 2: share of repeated dishes that reach APPLIED. */
    static final double MIN_APPLIED_SHARE = 0.20;
    private static final int[] H = {30, 60, 90, 120};
    private static final int NAME_WIDTH = 26;

    private FoodGateReport() {}

    /**
     * A repeated dish of one subject (at least 3 meals of at least 15 g in the train window).
     *
     * @param fit null when the dish had no clean meal
     */
    record Dish(String key, boolean matched, Double gi, int meals, int cleanMeals, FoodFit fit) {
        FoodStatus status() {
            return fit == null ? FoodStatus.LEARNING : fit.status();
        }

        boolean applied() {
            return status() == FoodStatus.APPLIED;
        }

        /** At least 3 clean meals: fitted and scored leave-one-meal-out. */
        boolean fitted() {
            return fit != null && !fit.heldOut().isEmpty();
        }

        Stats stats() {
            return fit == null ? Stats.EMPTY : Stats.of(fit.heldOut());
        }
    }

    /**
     * Gate line 1, out of selection: one APPLIED matched dish's clean VAL meals, each replayed over 180 min at
     * catalog and at the dish's train-learned factor.
     *
     * @param heldOut the scored meals (a clean meal whose replay has no sample is left out)
     */
    record ValDish(String key, int cleanMeals, List<HeldOut> heldOut) {
        Stats stats() {
            return Stats.of(heldOut);
        }
    }

    /**
     * One subject: its twin, its repeated dishes, its VAL replay without and with the APPLIED matched factors
     * (line 3) and its APPLIED matched dishes' VAL meals (line 1).
     */
    record SubjectResult(String id, int cgm, DigitalTwinCalibrator.Result twin, int trainMeals, int cleanMeals,
                         List<Dish> dishes, List<AnchorSample> valWithout, List<AnchorSample> valWith,
                         List<ValDish> line1Val) {
        boolean twinApplied() {
            return twin.improved();
        }

        boolean twinScored() {
            return !Double.isNaN(twin.maeBaseline());
        }
    }

    /**
     * Held-out sums: |error| over every sample at catalog and personal factors, and per meal the peak-height
     * error |max predicted - max actual| and the time-to-peak error |argmax predicted - argmax actual| (min).
     */
    record Stats(double cat, double pers, long n, double peakCat, double peakPers, double ttpCat, double ttpPers,
                 int meals) {
        static final Stats EMPTY = new Stats(0, 0, 0, 0, 0, 0, 0, 0);

        static Stats of(List<HeldOut> heldOut) {
            Stats out = EMPTY;
            for (HeldOut h : heldOut) {
                double cat = 0, pers = 0;
                for (AnchorSample s : h.catalog()) cat += s.absError();
                for (AnchorSample s : h.personal()) pers += s.absError();
                double[] pc = peak(h.catalog()), pp = peak(h.personal());
                boolean both = pc != null && pp != null;
                out = out.plus(new Stats(cat, pers, h.catalog().size(),
                        both ? pc[0] : 0, both ? pp[0] : 0, both ? pc[1] : 0, both ? pp[1] : 0, both ? 1 : 0));
            }
            return out;
        }

        /** {peak-height error, time-to-peak error} over one meal's samples; null when there are none. */
        static double[] peak(List<AnchorSample> samples) {
            if (samples.isEmpty()) return null;
            AnchorSample p = samples.get(0), a = samples.get(0);
            for (AnchorSample s : samples) {
                if (s.predicted() > p.predicted()) p = s;
                if (s.actual() > a.actual()) a = s;
            }
            return new double[]{Math.abs(p.predicted() - a.actual()), Math.abs(p.horizonMin() - a.horizonMin())};
        }

        Stats plus(Stats o) {
            return new Stats(cat + o.cat, pers + o.pers, n + o.n, peakCat + o.peakCat, peakPers + o.peakPers,
                    ttpCat + o.ttpCat, ttpPers + o.ttpPers, meals + o.meals);
        }

        double maeCat() { return n == 0 ? Double.NaN : cat / n; }
        double maePers() { return n == 0 ? Double.NaN : pers / n; }
    }

    /** Counts and held-out sums over a set of dishes. */
    private static final class Group {
        int repeated, fitted, applied;
        Stats all = Stats.EMPTY, appliedOnly = Stats.EMPTY;

        void add(Dish d) {
            repeated++;
            if (d.fitted()) {
                fitted++;
                all = all.plus(d.stats());
            }
            if (d.applied()) {
                applied++;
                appliedOnly = appliedOnly.plus(d.stats());
            }
        }
    }

    static String render(List<SubjectResult> results, List<String> skipped, boolean judged, boolean speed) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n===== GATE C [T1D-UOM]: per-food factors, dish tag as food key =====%n"));
        sb.append(String.format("catalog: %s | Gamma kernel | twin speed fit (uom.speed): %s | food learning on the "
                + "twin's TRAIN window, lines 1 and 3 on VAL%n", judged ? "yes (-Dcatalog.jdbc)" : "none", speed));
        skipped.forEach(s -> sb.append(s).append('\n'));
        subjects(sb, results);
        dishes(sb, results);
        groups(sb, results);
        valMeals(sb, results);
        gate(sb, results, judged);
        return sb.toString();
    }

    private static void subjects(StringBuilder sb, List<SubjectResult> results) {
        sb.append(String.format("%n-- per subject (train meals >= 15 g; clean = teaching meals; val MAE = pooled "
                + "30/60/90/120 without -> with APPLIED matched factors) --%n"));
        sb.append(String.format("%-5s %5s %5s %5s %5s %6s %-10s %5s %5s %4s %6s %8s %13s%n", "subj", "cgm", "twin",
                "aG×", "isf×", "tMaxG×", "twin conf", "meals", "clean", "rep", "fitted", "APPL(m)", "val MAE"));
        for (SubjectResult r : results) {
            var sc = r.twin().scales();
            long fitted = r.dishes().stream().filter(Dish::fitted).count();
            long appliedMatched = r.dishes().stream().filter(d -> d.matched() && d.applied()).count();
            sb.append(String.format("%-5s %5d %5s %5.2f %5.2f %6.2f %-10s %5d %5d %4d %6d %8d %6.3f->%6.3f%n",
                    r.id(), r.cgm(), r.twinScored() ? (r.twinApplied() ? "YES" : "no") : "n/a",
                    sc.agScale(), sc.isfScale(), sc.tMaxGScale(), r.twin().confidence(), r.trainMeals(),
                    r.cleanMeals(), r.dishes().size(), fitted, appliedMatched,
                    mae(r.valWithout()), mae(r.valWith())));
        }
    }

    private static void dishes(StringBuilder sb, List<SubjectResult> results) {
        sb.append(String.format("%n-- per repeated dish (>= 3 meals of >= 15 g in the train window); held-out "
                + "leave-one-meal-out, catalog -> personal --%n"));
        sb.append(String.format("%-5s %-" + NAME_WIDTH + "s %-5s %4s %5s %5s %-10s %11s %13s %7s %13s %13s%n",
                "subj", "dish", "match", "GI", "meals", "clean", "status", "speed/str", "MAE 0-180", "change",
                "peak err", "ttp err min"));
        for (SubjectResult r : results) {
            for (Dish d : r.dishes()) {
                Stats st = d.stats();
                boolean fitted = d.fitted();
                sb.append(String.format("%-5s %-" + NAME_WIDTH + "s %-5s %4s %5d %5d %-10s %11s %13s %7s %13s %13s%n",
                        r.id(), trim(T1dUomDataset.dishOf(d.key())), d.matched() ? "yes" : "no",
                        d.gi() == null ? "-" : String.format("%.0f", d.gi()), d.meals(), d.cleanMeals(), d.status(),
                        fitted ? String.format("%.2f/%.2f", d.fit().factor().speed(), d.fit().factor().strength()) : "-",
                        fitted ? arrow(st.maeCat(), st.maePers(), 3) : "-",
                        fitted ? pct(st.maeCat(), st.maePers()) : "-",
                        fitted ? perMeal(st.peakCat(), st.peakPers(), st.meals(), 2) : "-",
                        fitted ? perMeal(st.ttpCat(), st.ttpPers(), st.meals(), 0) : "-"));
            }
        }
    }

    private static void groups(StringBuilder sb, List<SubjectResult> results) {
        sb.append(String.format("%n-- rows: held-out MAE 0-180 min [mmol/L] catalog -> personal; peak and "
                + "time-to-peak errors are per held-out meal of fitted dishes --%n"));
        sb.append(String.format("%-22s %4s %6s %7s %6s %24s %24s %13s %13s%n", "row", "rep", "fitted", "APPLIED",
                "APPL%", "MAE fitted (n)", "MAE APPLIED (n)", "peak err", "ttp err min"));
        row(sb, "matched dishes", results, r -> true, Dish::matched);
        row(sb, "unmatched dishes", results, r -> true, d -> !d.matched());
        row(sb, "twin-applied subjects", results, SubjectResult::twinApplied, d -> true);
        row(sb, "twin-not-applied subj.", results, r -> !r.twinApplied(), d -> true);
        row(sb, "pooled", results, r -> true, d -> true);
    }

    private static void row(StringBuilder sb, String name, List<SubjectResult> results,
                            Predicate<SubjectResult> subjects, Predicate<Dish> dishes) {
        Group g = group(results, subjects, dishes);
        Stats a = g.all, ap = g.appliedOnly;
        sb.append(String.format("%-22s %4d %6d %7d %5.1f%% %24s %24s %13s %13s%n", name, g.repeated, g.fitted,
                g.applied, g.repeated == 0 ? Double.NaN : 100.0 * g.applied / g.repeated,
                arrow(a.maeCat(), a.maePers(), 3) + " (" + a.n() + ")",
                arrow(ap.maeCat(), ap.maePers(), 3) + " (" + ap.n() + ")",
                perMeal(a.peakCat(), a.peakPers(), a.meals(), 2),
                perMeal(a.ttpCat(), a.ttpPers(), a.meals(), 0)));
    }

    private static Group group(List<SubjectResult> results, Predicate<SubjectResult> subjects,
                               Predicate<Dish> dishes) {
        Group g = new Group();
        for (SubjectResult r : results) {
            if (!subjects.test(r)) continue;
            for (Dish d : r.dishes()) if (dishes.test(d)) g.add(d);
        }
        return g;
    }

    private static void valMeals(StringBuilder sb, List<SubjectResult> results) {
        sb.append(String.format("%n-- line 1: clean VAL meals of APPLIED matched dishes, 180-min replay on the twin's "
                + "applied scales, catalog -> train-learned factor --%n"));
        sb.append(String.format("%-5s %-" + NAME_WIDTH + "s %5s %6s %7s %13s %7s %13s %13s%n", "subj", "dish",
                "clean", "scored", "samples", "MAE 0-180", "change", "peak err", "ttp err min"));
        for (SubjectResult r : results) {
            for (ValDish v : r.line1Val()) {
                Stats st = v.stats();
                sb.append(String.format("%-5s %-" + NAME_WIDTH + "s %5d %6d %7d %13s %7s %13s %13s%n", r.id(),
                        trim(T1dUomDataset.dishOf(v.key())), v.cleanMeals(), st.meals(), st.n(),
                        arrow(st.maeCat(), st.maePers(), 3), pct(st.maeCat(), st.maePers()),
                        perMeal(st.peakCat(), st.peakPers(), st.meals(), 2),
                        perMeal(st.ttpCat(), st.ttpPers(), st.meals(), 0)));
            }
        }
    }

    private static void gate(StringBuilder sb, List<SubjectResult> results, boolean judged) {
        // Line 3 pools the subjects the twin harness pools (twin scored), on the twin's applied scales.
        double[] sumWithout = new double[H.length + 1], sumWith = new double[H.length + 1];
        long[] n = new long[H.length + 1];
        boolean anyApplied = false;   // a scored subject with an APPLIED matched dish: otherwise with == without
        for (SubjectResult r : results) {
            // A subject whose twin was not scored (maeBaseline NaN, e.g. too few training anchors) has no twin
            // VAL score: T1dUomCalibrationValidationTest leaves it out of its pooled MAE, so line 3 leaves it
            // out too and stays on the same subjects as the twin gate.
            if (!r.twinScored()) continue;
            accumulate(r.valWithout(), sumWithout, n);
            accumulate(r.valWith(), sumWith, null);
            anyApplied |= r.dishes().stream().anyMatch(d -> d.matched() && d.applied());
        }
        sb.append(String.format("%n-- line 3: VAL pooled MAE [mmol/L] on the twin's applied scales, foodFactors "
                + "none -> APPLIED matched dishes --%n"));
        for (int k = 0; k <= H.length; k++) {
            String h = k < H.length ? H[k] + "min" : "all";
            sb.append(String.format("%-6s n=%-6d %.4f -> %.4f (%+.2f%%)%n", h, n[k], ratio(sumWithout[k], n[k]),
                    ratio(sumWith[k], n[k]), changePct(ratio(sumWithout[k], n[k]), ratio(sumWith[k], n[k]))));
        }

        if (!judged) {
            sb.append("GATE C: NOT JUDGED (no catalog)\n");
            return;
        }
        Group m = group(results, r -> true, Dish::matched);
        Stats ap = m.appliedOnly;
        sb.append(String.format("context - line 1 selection (train LOO, passes by construction): catalog %.3f -> "
                        + "personal %.3f (%s), %d dish(es), %d samples%n",
                ap.maeCat(), ap.maePers(), pct(ap.maeCat(), ap.maePers()), m.applied, ap.n()));
        Stats val = Stats.EMPTY;
        int dishes = 0;
        for (SubjectResult r : results) {
            for (ValDish v : r.line1Val()) {
                val = val.plus(v.stats());
                if (!v.heldOut().isEmpty()) dishes++;
            }
        }
        Boolean line1 = null;   // null = not judged
        if (val.meals() < MIN_VAL_MEALS) {
            sb.append(String.format("GATE C: NOT JUDGED - line 1: %d clean VAL meals of APPLIED matched dishes "
                    + "(< %d)%n", val.meals(), MIN_VAL_MEALS));
        } else {
            line1 = val.maePers() <= (1.0 - MIN_GAIN) * val.maeCat();
            sb.append(String.format("GATE C: %s - line 1: VAL 0-180 min MAE on clean VAL meals of APPLIED matched "
                            + "dishes >= %.0f%% lower: catalog %.3f -> personal %.3f (%s), %d meals, %d samples, "
                            + "%d dish(es)%n", line1 ? "PASS" : "FAIL", 100 * MIN_GAIN, val.maeCat(), val.maePers(),
                    pct(val.maeCat(), val.maePers()), val.meals(), val.n(), dishes));
        }
        double share = m.repeated == 0 ? Double.NaN : (double) m.applied / m.repeated;
        boolean line2 = m.repeated > 0 && share >= MIN_APPLIED_SHARE;
        sb.append(String.format("GATE C: %s - line 2: APPLIED / repeated matched dishes (>= 3 meals >= 15 g, train) "
                        + ">= %.0f%%: %d / %d = %.1f%%%n",
                line2 ? "PASS" : "FAIL", 100 * MIN_APPLIED_SHARE, m.applied, m.repeated, 100 * share));
        int all = H.length;
        double without = ratio(sumWithout[all], n[all]), with = ratio(sumWith[all], n[all]);
        Boolean line3 = null;   // null = not judged: no factor applied, so "with" is "without"
        if (!anyApplied) {
            sb.append("GATE C: NOT JUDGED - line 3: no twin-scored subject has an APPLIED matched dish\n");
        } else {
            line3 = n[all] > 0 && with <= without;
            sb.append(String.format("GATE C: %s - line 3: VAL pooled 30/60/90/120 MAE with APPLIED matched factors "
                            + "not worse: without %.4f -> with %.4f, n=%d%n",
                    line3 ? "PASS" : "FAIL", without, with, n[all]));
        }
        boolean anyFail = Boolean.FALSE.equals(line1) || !line2 || Boolean.FALSE.equals(line3);
        String notJudged = line1 == null && line3 == null ? "lines 1 and 3" : line1 == null ? "line 1" : "line 3";
        sb.append(anyFail ? "Gate C overall: FAIL\n"
                : line1 == null || line3 == null ? "Gate C overall: NOT JUDGED (" + notJudged + " not judged)\n"
                : "Gate C overall: PASS\n");
    }

    /** Adds |error| per horizon index and to the last ("all") slot; counts into {@code n} when given. */
    private static void accumulate(List<AnchorSample> samples, double[] sum, long[] n) {
        for (AnchorSample s : samples) {
            int k = indexOf(s.horizonMin());
            if (k < 0) continue;
            sum[k] += s.absError();
            sum[H.length] += s.absError();
            if (n != null) {
                n[k]++;
                n[H.length]++;
            }
        }
    }

    /** Pooled MAE of samples over the 30/60/90/120-min horizons. */
    private static double mae(List<AnchorSample> samples) {
        double[] sum = new double[H.length + 1];
        long[] n = new long[H.length + 1];
        accumulate(samples, sum, n);
        return ratio(sum[H.length], n[H.length]);
    }

    private static int indexOf(int h) {
        for (int k = 0; k < H.length; k++) if (H[k] == h) return k;
        return -1;
    }

    private static double ratio(double sum, long n) {
        return n == 0 ? Double.NaN : sum / n;
    }

    /** Relative change of {@code after} against {@code before} in percent (negative = lower). */
    private static double changePct(double before, double after) {
        return before > 0 ? 100.0 * (after - before) / before : Double.NaN;
    }

    private static String pct(double before, double after) {
        return String.format("%+.1f%%", changePct(before, after));
    }

    /** Per-meal means of two sums as "catalog->personal", or "n/a" when no meal had a peak pair (no 0/0). */
    private static String perMeal(double catSum, double persSum, int meals, int decimals) {
        return meals == 0 ? "n/a" : arrow(catSum / meals, persSum / meals, decimals);
    }

    private static String arrow(double before, double after, int decimals) {
        String f = "%." + decimals + "f";
        return String.format(f + "->" + f, before, after);
    }

    private static String trim(String s) {
        return s.length() <= NAME_WIDTH ? s : s.substring(0, NAME_WIDTH - 1) + "~";
    }
}
