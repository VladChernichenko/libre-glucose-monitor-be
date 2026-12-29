package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.backtest.AbsorptionSpeedGate;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Data-gated validation of the digital twin against the T1D-UOM (Manchester) cohort: per subject,
 * estimate settings from the logs, fit the twin on the earlier 80% of the logged window and score the
 * held-out 20% at 30/60/90/120 min against the un-calibrated model and a flat persistence forecast.
 *
 * <p>Run: {@code ./gradlew test --tests '*T1dUomCalibrationValidationTest' -Duom.dir="/path/to/dataset"}.</p>
 */
class T1dUomCalibrationValidationTest {

    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-0000000000d3");
    private static final double TRAIN_FRACTION = 0.8;
    private static final int MIN_CGM = 500;
    private static final double BAND_MMOL = 2.0; // "accurate" = within ±2 mmol/L
    private static final int[] H = {30, 60, 90, 120};

    /** Per-horizon accumulators: [0]=n, then |err| sums and within-band counts for model, twin, persistence. */
    private static final class Acc {
        final double[] n = new double[4], aeBase = new double[4], aeTwin = new double[4], aePers = new double[4],
                inBase = new double[4], inTwin = new double[4], inPers = new double[4], biasTwin = new double[4];

        void add(List<AnchorSample> base, List<AnchorSample> twin) {
            for (int i = 0; i < base.size() && i < twin.size(); i++) {
                AnchorSample b = base.get(i), t = twin.get(i);
                int k = idx(b.horizonMin());
                if (k < 0) continue;
                n[k]++;
                double eb = Math.abs(b.predicted() - b.actual()), et = Math.abs(t.predicted() - t.actual()),
                        ep = Math.abs(b.baseline() - b.actual());
                aeBase[k] += eb; aeTwin[k] += et; aePers[k] += ep;
                if (eb <= BAND_MMOL) inBase[k]++;
                if (et <= BAND_MMOL) inTwin[k]++;
                if (ep <= BAND_MMOL) inPers[k]++;
                biasTwin[k] += t.predicted() - t.actual();
            }
        }

        void merge(Acc o) {
            for (int k = 0; k < 4; k++) {
                n[k] += o.n[k]; aeBase[k] += o.aeBase[k]; aeTwin[k] += o.aeTwin[k]; aePers[k] += o.aePers[k];
                inBase[k] += o.inBase[k]; inTwin[k] += o.inTwin[k]; inPers[k] += o.inPers[k];
                biasTwin[k] += o.biasTwin[k];
            }
        }

        static int idx(int h) {
            for (int k = 0; k < H.length; k++) if (H[k] == h) return k;
            return -1;
        }
    }

    private record Row(String id, T1dUomDataset.Profile p, int cgm, DigitalTwinCalibrator.Result r, Acc acc) {}

    @Test
    void learnsSettingsAndScoresTwinOutOfSample() throws Exception {
        Path root = Path.of(System.getProperty("uom.dir", ""));
        Assumptions.assumeTrue(!root.toString().isBlank() && Files.isDirectory(root.resolve("Glucose Data")),
                "T1D-UOM dataset not present - set -Duom.dir=... to run");

        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService predictor = new HovorkaGlucosePredictionService(
                mock(HovorkaParameterService.class), new HovorkaOdeSolver(gut), new BasalInsulinResolver(),
                mock(UserInsulinPreferencesService.class), gut,
                mock(UserSettingsService.class), PredictionResidualProvider.NONE);
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.maxAnchors = 200;

        List<Row> rows = new ArrayList<>();
        for (T1dUomDataset.Subject s : T1dUomDataset.loadAll(root)) {
            if (s.cgm().size() < MIN_CGM) {
                System.out.printf("%s skipped: %d CGM readings in logged window%n", s.id(), s.cgm().size());
                continue;
            }
            HovorkaParameters base = personalParams(s.profile());
            int boundary = (int) Math.floor(s.cgm().size() * TRAIN_FRACTION);
            UserSettingsDTO settings = personalSettings(s.profile());
            PredictionReplayEngine train = new PredictionReplayEngine(predictor, base, rapidIob, settings, USER,
                    s.cgm().subList(0, boundary), s.events(), cfg);
            PredictionReplayEngine val = new PredictionReplayEngine(predictor, base, rapidIob, settings, USER,
                    s.cgm().subList(boundary, s.cgm().size()), s.events(), cfg);

            DigitalTwinCalibrator.Result r = new DigitalTwinCalibrator().calibrate(train, val);
            Acc acc = new Acc();
            TwinScales used = r.improved() ? r.scales() : TwinScales.neutral();
            acc.add(val.replay(TwinScales.neutral()), val.replay(used));
            rows.add(new Row(s.id(), s.profile(), s.cgm().size(), r, acc));
        }

        System.out.print(render(rows));
        assertThat(rows).isNotEmpty();
    }

    static HovorkaParameters personalParams(T1dUomDataset.Profile p) {
        // -Duom.weight=75 overrides the TDD-derived weight (the dataset ships no demographics).
        String fixed = System.getProperty("uom.weight");
        double w = fixed != null ? Double.parseDouble(fixed) : p.weightKg();
        double vG = HovorkaParameters.VG_PER_KG * w;
        double f01 = HovorkaParameters.F01_PER_KG * w;
        double egp0 = HovorkaParameters.EGP0_PER_KG * w;
        return new HovorkaParameters(vG, f01, f01, egp0,
                HovorkaParameters.K12_POP, HovorkaParameters.K21_POP, 45.0 / 1.68, 1.0, p.isfMmolPerU(), w);
    }

    /**
     * The settings every UOM replay runs with, as production's twin replays the user's own settings: the
     * subject's carb ratio (estimated from the logs) in every meal window, at the model ISF of
     * {@link #personalParams}. The forecast sizes each meal by its window's ratio ({@code mealWindowFactor});
     * with no settings every meal entered at the neutral magnitude, so the twin's meal scale had to stand in
     * for the carb ratio and pinned at its 0.5 floor (on Gamma for 6 of 15 subjects). A ratio outside
     * 3-30 g/U keeps the neutral magnitude, as in production.
     */
    static UserSettingsDTO personalSettings(T1dUomDataset.Profile p) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(p.isfMmolPerU());
        s.setCsfFromRatio(MealWindow.BREAKFAST, p.carbRatioGPerU());
        s.setCsfFromRatio(MealWindow.LUNCH, p.carbRatioGPerU());
        s.setCsfFromRatio(MealWindow.DINNER, p.carbRatioGPerU());
        s.setCsfFromRatio(MealWindow.NIGHT, p.carbRatioGPerU());
        return s;
    }

    private static String render(List<Row> rows) {
        StringBuilder sb = new StringBuilder("\n===== T1D-UOM: SETTINGS ESTIMATED FROM LOGS =====\n");
        sb.append(String.format("%-5s %-5s %6s %5s %5s %6s %6s %6s %6s %4s %6s %6s %6s %7s %6s%n",
                "subj", "ther", "days", "meals", "bol", "bol/d", "bas/d", "TDD", "CR", "nCR",
                "CR-B", "CR-L", "CR-D", "ISFclin", "kg"));
        for (Row w : rows) {
            var p = w.p();
            sb.append(String.format("%-5s %-5s %6.1f %5d %5d %6.1f %6.1f %6.1f %6.1f %4d %6.1f %6.1f %6.1f %7.2f %6.0f%n",
                    w.id(), p.therapy(), p.loggedDays(), p.meals(), p.boluses(), p.bolusPerDayU(), p.basalPerDayU(),
                    p.tddU(), p.carbRatioGPerU(), p.crPairs(), p.crBreakfast(), p.crLunch(), p.crDinner(),
                    p.isfClinicalMmolPerU(), p.weightKg()));
        }

        sb.append("\n===== TWIN CALIBRATION (fit 80% / score later 20%) =====\n");
        sb.append(String.format("%-5s %5s %6s %6s %6s %6s %6s %8s %8s %6s %7s %-9s%n",
                "subj", "cgm", "isf×", "aG×", "egp×", "ISF→", "CR→", "baseMAE", "twinMAE", "impr%", "applied", "conf"));
        Acc all = new Acc();
        int applied = 0, scored = 0;
        for (Row w : rows) {
            var r = w.r();
            if (Double.isNaN(r.maeBaseline())) {
                sb.append(String.format("%-5s %5d  (%s)%n", w.id(), w.cgm(), r.status()));
                continue;
            }
            scored++;
            if (r.improved()) applied++;
            all.merge(w.acc());
            double isfS = r.scales().isfScale(), agS = r.scales().agScale();
            // Learned clinical ISF and the carb ratio the learned ISF/meal-size balance implies.
            double isfLearned = w.p().isfClinicalMmolPerU() * isfS;
            double crLearned = w.p().carbRatioGPerU() * isfS / agS;
            sb.append(String.format("%-5s %5d %6.2f %6.2f %6.2f %6.2f %6.1f %8.2f %8.2f %5.1f%% %7s %-9s%n",
                    w.id(), w.cgm(), isfS, agS, r.scales().egpScale(), isfLearned, crLearned,
                    r.maeBaseline(), r.maeCalibrated(),
                    100 * (r.maeBaseline() - r.maeCalibrated()) / r.maeBaseline(),
                    r.improved() ? "YES" : "no", r.confidence() + "  " + r.status()));
        }
        sb.append(String.format("scored %d, twin applied on %d%n", scored, applied));

        sb.append("\n===== POOLED HOLD-OUT ACCURACY (twin only where applied) =====\n");
        sb.append(String.format("%-8s %6s | %-17s | %-17s | %-17s | %6s%n", "horizon", "n",
                "model MAE / ±2", "twin MAE / ±2", "persist MAE / ±2", "bias"));
        for (int k = 0; k < 4; k++) {
            double n = all.n[k];
            if (n == 0) continue;
            sb.append(String.format("%-8s %6.0f | %5.2f  %6.1f%%    | %5.2f  %6.1f%%    | %5.2f  %6.1f%%    | %+5.2f%n",
                    H[k] + "min", n, all.aeBase[k] / n, 100 * all.inBase[k] / n, all.aeTwin[k] / n,
                    100 * all.inTwin[k] / n, all.aePers[k] / n, 100 * all.inPers[k] / n, all.biasTwin[k] / n));
        }
        return sb.toString();
    }

    /** Gate B: person-wide absorption speed off vs on, both under the Gamma kernel. */
    @Test
    void absorptionSpeedGate() throws Exception {
        Path root = Path.of(System.getProperty("uom.dir", ""));
        Assumptions.assumeTrue(!root.toString().isBlank() && Files.isDirectory(root.resolve("Glucose Data")),
                "T1D-UOM dataset not present - set -Duom.dir=... to run");
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService predictor = new HovorkaGlucosePredictionService(
                mock(HovorkaParameterService.class), new HovorkaOdeSolver(gut), new BasalInsulinResolver(),
                mock(UserInsulinPreferencesService.class), gut,
                mock(UserSettingsService.class), PredictionResidualProvider.NONE);
        predictor.setGammaAbsorptionEnabled(true);
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.maxAnchors = 200;
        List<AbsorptionSpeedGate.SubjectReplay> subs = new ArrayList<>();
        for (T1dUomDataset.Subject s : T1dUomDataset.loadAll(root)) {
            if (s.cgm().size() < MIN_CGM) continue;
            HovorkaParameters base = personalParams(s.profile());
            int boundary = (int) Math.floor(s.cgm().size() * TRAIN_FRACTION);
            UserSettingsDTO settings = personalSettings(s.profile());
            subs.add(new AbsorptionSpeedGate.SubjectReplay(s.id(),
                    new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, s.cgm().subList(0, boundary), s.events(), cfg),
                    new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, s.cgm().subList(boundary, s.cgm().size()), s.events(), cfg)));
        }
        AbsorptionSpeedGate.run("T1D-UOM", subs);
    }
}
