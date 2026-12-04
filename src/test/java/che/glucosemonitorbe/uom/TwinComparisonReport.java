package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.TwinScales;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Data and text of the twin comparison report ({@link T1dUomTwinComparisonTest}): per arm, per subject and
 * pooled, the VAL MAE at 30/60/90/120 min with neutral scales and with the twin's applied scales; then the
 * T1 -> N1, N1 -> N2 and N1 -> N3 comparison of the pooled MAE on the twin-applied scales.
 */
final class TwinComparisonReport {

    static final int[] H = {30, 60, 90, 120};
    /** The all-horizons slot of {@link Mae}. */
    static final int ALL = H.length;
    /** A subject whose all-horizon twin MAE moves less than this counts as unchanged [mmol/L]. */
    private static final double SAME = 0.0005;
    private static final int LEFT_WIDTH = 48;

    private TwinComparisonReport() {}

    /** One arm on one subject: its calibration and its VAL replay at neutral scales and at the applied scales. */
    record Arm(DigitalTwinCalibrator.Result r, List<AnchorSample> neutral, List<AnchorSample> twin) {
        static Arm score(DigitalTwinCalibrator.Result r, PredictionReplayEngine val) {
            List<AnchorSample> neutral = val.replay(TwinScales.neutral());
            return new Arm(r, neutral, r.improved() ? val.replay(r.scales()) : neutral);
        }

        /** The scales the live forecast uses: the twin's when applied, neutral when not. */
        TwinScales used() {
            return r.improved() ? r.scales() : TwinScales.neutral();
        }

        /** As the twin harness: a twin with too few training anchors has no VAL score and is not pooled. */
        boolean scored() {
            return !Double.isNaN(r.maeBaseline());
        }
    }

    /** N3's food learning on the TRAIN window: candidate meals, clean meals, foods fitted (>= 3 clean), APPLIED. */
    record Food(int meals, int cleanMeals, int fitted, Map<String, FoodFactor> applied) {}

    record SubjectArms(String id, int cgm, Arm t0, Arm t1, Arm n1, Arm n2, Arm n3, Food food) {}

    private record ArmDef(String name, String title, Function<SubjectArms, Arm> get) {}

    private static final List<ArmDef> ARMS = List.of(
            new ArmDef("T0", "today (as it ran): calibrated on Dalla Man, scored on Dalla Man", SubjectArms::t0),
            new ArmDef("T1", "today on live: calibrated on Dalla Man (today's twin), scored on Gamma",
                    SubjectArms::t1),
            new ArmDef("N1", "new twin: calibrated on Gamma, no speed fit, no food factors, scored on Gamma",
                    SubjectArms::n1),
            new ArmDef("N2", "new twin + speed (B): calibrated on Gamma with fitAbsorptionSpeed, scored on Gamma",
                    SubjectArms::n2),
            new ArmDef("N3", "new twin + food factors (C): calibrated and scored on Gamma with the APPLIED "
                    + "train-learned factors on both engines", SubjectArms::n3));

    /** Paired |error| sums per horizon (slot {@link #ALL} = every horizon), neutral side and twin side. */
    static final class Mae {
        final double[] neutral = new double[H.length + 1];
        final double[] twin = new double[H.length + 1];
        final long[] n = new long[H.length + 1];

        static Mae of(Arm a) {
            return new Mae().add(a);
        }

        Mae add(Arm a) {
            for (int i = 0; i < a.neutral().size() && i < a.twin().size(); i++) {
                AnchorSample b = a.neutral().get(i), t = a.twin().get(i);
                int k = indexOf(b.horizonMin());
                if (k < 0) continue;
                for (int slot : new int[]{k, ALL}) {
                    neutral[slot] += b.absError();
                    twin[slot] += t.absError();
                    n[slot]++;
                }
            }
            return this;
        }

        double neutral(int k) {
            return n[k] == 0 ? Double.NaN : neutral[k] / n[k];
        }

        double twin(int k) {
            return n[k] == 0 ? Double.NaN : twin[k] / n[k];
        }
    }

    static String render(List<SubjectArms> rows, List<String> skipped) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%n===== TWIN COMPARISON [T1D-UOM]: today's twin vs the Gamma twin of switch B / C "
                + "=====%n"));
        sb.append(String.format("fit on the earlier 80 %%, scored on the later 20 %% (VAL); MAE [mmol/L] neutral -> "
                + "twin, twin = applied scales (neutral where not applied); dataset without catalog GI%n"));
        skipped.forEach(s -> sb.append(s).append('\n'));
        for (ArmDef a : ARMS) arm(sb, a, rows);
        food(sb, rows);
        checks(sb, rows);
        sb.append(String.format("%n===== COMPARISON: pooled VAL MAE on the twin-applied scales [mmol/L], scored "
                + "subjects =====%n"));
        compare(sb, "T1 -> N1 (today's twin on live -> new Gamma twin: what B or C does to everyone's twin)",
                rows, SubjectArms::t1, SubjectArms::n1);
        compare(sb, "N1 -> N2 (new twin -> + absorption-speed fit, switch B)", rows, SubjectArms::n1, SubjectArms::n2);
        compare(sb, "N1 -> N3 (new twin -> + APPLIED food factors, switch C)", rows, SubjectArms::n1, SubjectArms::n3);
        return sb.toString();
    }

    private static void arm(StringBuilder sb, ArmDef def, List<SubjectArms> rows) {
        sb.append(String.format("%n-- %s %s --%n", def.name(), def.title()));
        sb.append(String.format("%-5s %5s %5s %5s %6s %5s %-4s %-6s | %-12s  %-12s  %-12s  %-12s  %-12s | %s%n",
                "subj", "cgm", "isf×", "aG×", "tMaxG×", "egp×", "appl", "conf",
                "30min", "60min", "90min", "120min", "all", "status"));
        Mae pooled = new Mae();
        int scored = 0, applied = 0;
        for (SubjectArms s : rows) {
            Arm a = def.get().apply(s);
            TwinScales sc = a.r().scales();
            if (a.scored()) {
                pooled.add(a);
                scored++;
                if (a.r().improved()) applied++;
            }
            sb.append(String.format("%-5s %5d %5.2f %5.2f %6.2f %5.2f %-4s %-6s | %s | %s%n", s.id(), s.cgm(),
                    sc.isfScale(), sc.agScale(), sc.tMaxGScale(), sc.egpScale(),
                    !a.scored() ? "n/a" : a.r().improved() ? "YES" : "no", a.r().confidence(),
                    cells(Mae.of(a)), a.r().status()));
        }
        sb.append(String.format("%-" + LEFT_WIDTH + "s | %s |%n",
                String.format("pooled: %d scored, twin applied on %d", scored, applied), cells(pooled)));
        StringBuilder n = new StringBuilder("pooled n:");
        for (int k = 0; k <= ALL; k++) n.append(String.format(" %s %d", k < ALL ? H[k] + "min" : "all", pooled.n[k]));
        sb.append(n).append('\n');
    }

    private static void food(StringBuilder sb, List<SubjectArms> rows) {
        sb.append(String.format("%n-- N3 food learning: TRAIN window, on the N1 twin's applied scales, every dish keyed "
                + "by tag, no fixed factors --%n"));
        sb.append(String.format("%-5s %5s %5s %6s %4s  %s%n", "subj", "meals", "clean", "fitted", "APPL",
                "APPLIED dishes (speed/strength)"));
        int meals = 0, clean = 0, fitted = 0, applied = 0;
        for (SubjectArms s : rows) {
            Food f = s.food();
            meals += f.meals();
            clean += f.cleanMeals();
            fitted += f.fitted();
            applied += f.applied().size();
            List<String> dishes = new ArrayList<>();
            f.applied().forEach((key, factor) -> dishes.add(String.format("%s %.2f/%.2f",
                    T1dUomDataset.dishOf(key), factor.speed(), factor.strength())));
            sb.append(String.format("%-5s %5d %5d %6d %4d  %s%n", s.id(), f.meals(), f.cleanMeals(), f.fitted(),
                    f.applied().size(), dishes.isEmpty() ? "-" : String.join("; ", dishes)));
        }
        sb.append(String.format("%-5s %5d %5d %6d %4d%n", "all", meals, clean, fitted, applied));
    }

    /** The two kernels differ, and the arms sharing the Gamma VAL engine share its neutral replay. */
    private static void checks(StringBuilder sb, List<SubjectArms> rows) {
        Mae dm = new Mae(), gamma = new Mae();
        boolean sameNeutral = true;
        for (SubjectArms s : rows) {
            if (!s.t0().scored()) continue;
            dm.add(s.t0());
            gamma.add(s.n1());
            double n1 = Mae.of(s.n1()).neutral(ALL);
            sameNeutral &= Mae.of(s.t1()).neutral(ALL) == n1 && Mae.of(s.n2()).neutral(ALL) == n1;
        }
        sb.append(String.format("%n-- checks --%nkernel: pooled neutral VAL MAE Dalla Man (T0) %.4f vs Gamma (N1) %.4f "
                        + "-> %s%n", dm.neutral(ALL), gamma.neutral(ALL),
                dm.neutral(ALL) != gamma.neutral(ALL) ? "differ (flags took)" : "IDENTICAL (flag not applied?)"));
        sb.append(String.format("T1 / N1 / N2 neutral VAL MAE identical per subject (one Gamma VAL engine): %s%n",
                sameNeutral));
    }

    private static void compare(StringBuilder sb, String title, List<SubjectArms> rows,
                                Function<SubjectArms, Arm> from, Function<SubjectArms, Arm> to) {
        Mae before = new Mae(), after = new Mae();
        int same = 0;
        List<String> better = new ArrayList<>(), worse = new ArrayList<>();
        for (SubjectArms s : rows) {
            Arm x = from.apply(s), y = to.apply(s);
            if (!x.scored() || !y.scored()) continue;
            before.add(x);
            after.add(y);
            double d = Mae.of(y).twin(ALL) - Mae.of(x).twin(ALL);
            String id = String.format("%s %+.3f", s.id(), d);
            if (d <= -SAME) better.add(id);
            else if (d >= SAME) worse.add(id);
            else same++;
        }
        sb.append(title).append('\n');
        for (int k = 0; k <= ALL; k++) {
            double b = before.twin(k), a = after.twin(k);
            String n = before.n[k] == after.n[k] ? String.valueOf(before.n[k]) : before.n[k] + "/" + after.n[k];
            sb.append(String.format("  %-6s n=%-6s %.4f -> %.4f  (%+.4f, %+.2f%%)%n",
                    k < ALL ? H[k] + "min" : "all", n, b, a, a - b, 100 * (a - b) / b));
        }
        sb.append(String.format("  subjects (all-horizon twin MAE): improved %d, worse %d, same %d%n",
                better.size(), worse.size(), same));
        sb.append(String.format("    improved: %s%n    worse:    %s%n", better.isEmpty() ? "none" : String.join(", ", better),
                worse.isEmpty() ? "none" : String.join(", ", worse)));
    }

    /** neutral -> twin MAE at each horizon and over all. */
    private static String cells(Mae m) {
        List<String> out = new ArrayList<>();
        for (int k = 0; k <= ALL; k++) out.add(String.format("%-12s", String.format("%.3f->%.3f", m.neutral(k), m.twin(k))));
        return String.join("  ", out);
    }

    private static int indexOf(int h) {
        for (int k = 0; k < H.length; k++) if (H[k] == h) return k;
        return -1;
    }
}
