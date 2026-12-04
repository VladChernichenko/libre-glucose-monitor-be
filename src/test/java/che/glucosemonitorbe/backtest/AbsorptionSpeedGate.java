package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.AnchorSampleSource;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.Regime;
import che.glucosemonitorbe.hovorka.learning.TwinScales;

import java.util.List;

/**
 * Gate B report: per cohort, the twin calibrated with the person-wide absorption speed fit off vs on
 * (both under the Gamma kernel), scored on each subject's held-out replay with the applied scales.
 */
public final class AbsorptionSpeedGate {

    private static final int[] ALL_H = {30, 60, 90, 120};
    private static final double REQUIRED_GAIN = 0.02;
    private static final double EPS = 1e-9;
    /** Same tolerance the calibrator uses for "resting on a clamp" (replicated: it is package-private). */
    private static final double PINNED_TOLERANCE = 1e-3;

    private AbsorptionSpeedGate() {}

    public record SubjectReplay(String id, AnchorSampleSource train, AnchorSampleSource val) {}

    public record GateRow(String cohort, double meal60Off, double meal60On, double meal120Off, double meal120On,
                          double[] allOff, double[] allOn, int applied, int pinnedSpeed) {}

    /** Sum of |error| and count, per horizon index. */
    private static final class Acc {
        final double[] sum = new double[4];
        final double[] n = new double[4];
        final double[] mealSum = new double[2];
        final double[] mealN = new double[2];

        void add(List<AnchorSample> samples) {
            for (AnchorSample s : samples) {
                int k = indexOf(s.horizonMin());
                if (k >= 0) { sum[k] += s.absError(); n[k]++; }
                if (s.regime() == Regime.MEAL && (s.horizonMin() == 60 || s.horizonMin() == 120)) {
                    int m = s.horizonMin() == 60 ? 0 : 1;
                    mealSum[m] += s.absError();
                    mealN[m]++;
                }
            }
        }

        double all(int k) { return n[k] == 0 ? Double.NaN : sum[k] / n[k]; }
        double meal(int m) { return mealN[m] == 0 ? Double.NaN : mealSum[m] / mealN[m]; }

        static int indexOf(int h) {
            for (int k = 0; k < ALL_H.length; k++) if (ALL_H[k] == h) return k;
            return -1;
        }
    }

    public static GateRow run(String cohort, List<SubjectReplay> subjects) {
        Acc off = new Acc(), on = new Acc();
        int applied = 0, pinnedSpeed = 0, scored = 0;

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n===== GATE B [%s]: person-wide absorption speed, per subject =====%n", cohort));
        sb.append(String.format("%-10s %8s %8s %8s %8s  %s%n", "subject", "tMaxG×", "applied", "pinned", "valN", "status (speed on)"));

        for (SubjectReplay s : subjects) {
            DigitalTwinCalibrator.Config offCfg = new DigitalTwinCalibrator.Config();
            DigitalTwinCalibrator.Config onCfg = new DigitalTwinCalibrator.Config();
            onCfg.fitAbsorptionSpeed = true;
            DigitalTwinCalibrator.Result rOff = new DigitalTwinCalibrator(offCfg).calibrate(s.train(), s.val());
            DigitalTwinCalibrator.Result rOn = new DigitalTwinCalibrator(onCfg).calibrate(s.train(), s.val());
            if (Double.isNaN(rOn.maeBaseline()) || Double.isNaN(rOff.maeBaseline())) {
                sb.append(String.format("%-10s (insufficient anchors)%n", s.id()));
                continue;
            }
            scored++;
            double tMaxG = rOn.scales().tMaxGScale();
            boolean pinned = tMaxG <= TwinScales.MIN_SCALE + PINNED_TOLERANCE
                    || tMaxG >= TwinScales.MAX_SCALE - PINNED_TOLERANCE;
            if (rOn.improved()) applied++;
            if (pinned) pinnedSpeed++;
            sb.append(String.format("%-10s %8.2f %8s %8s %8d  %s%n", s.id(), rOn.scales().tMaxGScale(),
                    rOn.improved() ? "YES" : "no", pinned ? "PIN" : "-", rOn.valSamples(), rOn.status()));

            off.add(s.val().replay(rOff.improved() ? rOff.scales() : TwinScales.neutral()));
            on.add(s.val().replay(rOn.improved() ? rOn.scales() : TwinScales.neutral()));
        }

        double[] allOff = new double[4], allOn = new double[4];
        for (int k = 0; k < 4; k++) { allOff[k] = off.all(k); allOn[k] = on.all(k); }
        GateRow row = new GateRow(cohort, off.meal(0), on.meal(0), off.meal(1), on.meal(1),
                allOff, allOn, applied, pinnedSpeed);

        sb.append(String.format("scored %d, speed-fit twin applied on %d, tMaxGScale at bound (fit, whether or not applied) on %d%n", scored, applied, pinnedSpeed));
        sb.append(String.format("%n-- pooled MAE [mmol/L], speed off -> on --%n"));
        sb.append(String.format("meal @60   n=%.0f  %.3f -> %.3f (%+.1f%%)%n", off.mealN[0], row.meal60Off(), row.meal60On(), gain(row.meal60Off(), row.meal60On())));
        sb.append(String.format("meal @120  n=%.0f  %.3f -> %.3f (%+.1f%%)%n", off.mealN[1], row.meal120Off(), row.meal120On(), gain(row.meal120Off(), row.meal120On())));
        for (int k = 0; k < 4; k++) {
            sb.append(String.format("all  @%-4d n=%.0f  %.3f -> %.3f (%+.1f%%)%n", ALL_H[k], off.n[k], allOff[k], allOn[k], gain(allOff[k], allOn[k])));
        }
        sb.append(String.format("PASS 1 (meal MAE @60 and @120 >= 2%% better): %s%n", mealBetter(row) ? "yes" : "no"));
        sb.append(String.format("PASS 2 (meal not worse, no horizon worse): %s%n", notWorse(row) ? "yes" : "no"));
        System.out.print(sb);

        org.assertj.core.api.Assertions.assertThat(scored).isGreaterThan(0);
        return row;
    }

    /** Percent improvement (positive = on is better). */
    private static double gain(double off, double on) {
        return off > 0 ? 100.0 * (off - on) / off : Double.NaN;
    }

    static boolean mealBetter(GateRow r) {
        return r.meal60Off() > 0 && r.meal120Off() > 0
                && (r.meal60Off() - r.meal60On()) / r.meal60Off() >= REQUIRED_GAIN
                && (r.meal120Off() - r.meal120On()) / r.meal120Off() >= REQUIRED_GAIN;
    }

    /** False when any compared value is NaN: a missing score never passes the gate. */
    static boolean notWorse(GateRow r) {
        if (!noWorse(r.meal60Off(), r.meal60On()) || !noWorse(r.meal120Off(), r.meal120On())) return false;
        for (int k = 0; k < 4; k++) if (!noWorse(r.allOff()[k], r.allOn()[k])) return false;
        return true;
    }

    private static boolean noWorse(double off, double on) {
        return !Double.isNaN(off) && !Double.isNaN(on) && on <= off + EPS;
    }
}
