package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Event;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.food.CleanMealFilter;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.uom.TwinComparisonReport.Arm;
import che.glucosemonitorbe.uom.TwinComparisonReport.Food;
import che.glucosemonitorbe.uom.TwinComparisonReport.SubjectArms;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Report: today's digital twin against the twin that switch B or C brings, on the T1D-UOM (Manchester) cohort
 * (final-review finding I5, ruling R25). Turning on B or C moves EVERY user's twin calibration from Dalla Man
 * replays to Gamma replays; this measures that shift, then what the speed fit (B) and food factors (C) add.
 *
 * <p>Same subjects, CGM filter, split, settings, anchors and engines as
 * {@link T1dUomCalibrationValidationTest} {@code learnsSettingsAndScoresTwinOutOfSample} (dataset without catalog
 * GI). Per subject, each arm calibrates on the earlier 80 % and is scored on the later 20 % at 30/60/90/120 min,
 * neutral scales vs the twin's scales where applied (neutral where not):</p>
 * <ul>
 *   <li>T0 today (as it ran): calibrated and scored on Dalla Man - reproduces the twin harness;</li>
 *   <li>T1 today on live: the T0 twin, scored on Gamma (the live kernel) - what users get today;</li>
 *   <li>N1 new twin: calibrated and scored on Gamma, no speed fit, no food factors - what B or C does to everyone;</li>
 *   <li>N2 new twin + speed (B): as N1 with {@code fitAbsorptionSpeed};</li>
 *   <li>N3 new twin + food factors (C): food factors learned on the TRAIN window as the gate C harness learns
 *       them (every dish keyed by tag, no fixed factors) on the food-free N1 twin; the APPLIED ones go into
 *       {@code cfg.foodFactors} of both engines and the twin is calibrated again, as production does.</li>
 * </ul>
 * A report, not a check: it asserts only that subjects were processed and that the two kernels differ.
 *
 * <p>Run: {@code ./gradlew cleanTest test --tests '*T1dUomTwinComparisonTest' -Duom.dir=/path/to/dataset -i}.</p>
 */
class T1dUomTwinComparisonTest {

    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-0000000000d3");
    private static final double TRAIN_FRACTION = 0.8;
    private static final int MIN_CGM = 500;
    private static final int MAX_ANCHORS = 200;
    /** A meal that may teach a food (as the gate C harness and the nightly food fit). */
    private static final double MIN_MEAL_CARBS = 15.0;
    /** The food fit's replay: anchored at the meal, every 5 min over 0-180 min. */
    private static final int FOOD_HORIZON_MIN = 180;
    private static final int[] FOOD_SAMPLE_HORIZONS =
            IntStream.rangeClosed(1, FOOD_HORIZON_MIN / 5).map(i -> i * 5).toArray();

    @Test
    void comparesTodaysTwinWithTheGammaTwin() throws Exception {
        Path root = Path.of(System.getProperty("uom.dir", ""));
        Assumptions.assumeTrue(!root.toString().isBlank() && Files.isDirectory(root.resolve("Glucose Data")),
                "T1D-UOM dataset not present - set -Duom.dir=... to run");

        // One predictor per kernel, each flag set explicitly (a predictor built with `new` runs Dalla Man).
        HovorkaGlucosePredictionService dallaMan = predictor(false);
        HovorkaGlucosePredictionService gamma = predictor(true);
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);

        long started = System.nanoTime();
        List<SubjectArms> rows = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (T1dUomDataset.Subject s : T1dUomDataset.loadAll(root)) {
            if (s.cgm().size() < MIN_CGM) {
                skipped.add(String.format("%s skipped: %d CGM readings in logged window", s.id(), s.cgm().size()));
                continue;
            }
            long t0 = System.nanoTime();
            rows.add(subject(s, dallaMan, gamma, rapidIob));
            System.out.printf("[twin cmp] subject %s done in %.0f s%n", s.id(), (System.nanoTime() - t0) / 1e9);
        }
        System.out.print(TwinComparisonReport.render(rows, skipped));
        System.out.printf("[twin cmp] runtime %.0f s%n", (System.nanoTime() - started) / 1e9);

        assertThat(rows).isNotEmpty();
        // The flags took: neutral-scale VAL replays differ between the Dalla Man and the Gamma engines.
        assertThat(rows).anyMatch(r -> TwinComparisonReport.Mae.of(r.t0()).neutral(TwinComparisonReport.ALL)
                != TwinComparisonReport.Mae.of(r.n1()).neutral(TwinComparisonReport.ALL));
    }

    private static HovorkaGlucosePredictionService predictor(boolean gammaKernel) {
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService p = new HovorkaGlucosePredictionService(
                mock(HovorkaParameterService.class), new HovorkaOdeSolver(gut), new BasalInsulinResolver(),
                mock(UserInsulinPreferencesService.class), gut,
                mock(UserSettingsService.class), PredictionResidualProvider.NONE);
        p.setGammaAbsorptionEnabled(gammaKernel);
        return p;
    }

    private static SubjectArms subject(T1dUomDataset.Subject s, HovorkaGlucosePredictionService dallaMan,
                                       HovorkaGlucosePredictionService gamma, RapidInsulinIobParameters rapidIob) {
        HovorkaParameters base = T1dUomCalibrationValidationTest.personalParams(s.profile());
        UserSettingsDTO settings = T1dUomCalibrationValidationTest.personalSettings(s.profile());
        int boundary = (int) Math.floor(s.cgm().size() * TRAIN_FRACTION);
        List<Reading> trainCgm = s.cgm().subList(0, boundary);
        List<Reading> valCgm = s.cgm().subList(boundary, s.cgm().size());
        Engines dm = Engines.of(dallaMan, base, settings, rapidIob, trainCgm, valCgm, s.events(), Map.of());
        Engines g = Engines.of(gamma, base, settings, rapidIob, trainCgm, valCgm, s.events(), Map.of());

        // T0 / T1: today's twin, calibrated on Dalla Man replays; scored on Dalla Man, then on Gamma (live).
        DigitalTwinCalibrator.Result today = calibrate(dm, false);
        Arm t0 = Arm.score(today, dm.val());
        Arm t1 = Arm.score(today, g.val());
        // N1 / N2: the twin calibrated on Gamma replays, without and with the absorption-speed fit.
        Arm n1 = Arm.score(calibrate(g, false), g.val());
        Arm n2 = Arm.score(calibrate(g, true), g.val());
        // N3: food factors learned on TRAIN on the food-free N1 twin, then the twin calibrated again with them.
        Food food = learnFood(s.events(), trainCgm, gamma, base, settings, rapidIob, n1.used());
        Arm n3 = n1;   // no APPLIED factor: N3's engines and fit are N1's exactly
        if (!food.applied().isEmpty()) {
            Engines f = Engines.of(gamma, base, settings, rapidIob, trainCgm, valCgm, s.events(), food.applied());
            n3 = Arm.score(calibrate(f, false), f.val());
        }
        return new SubjectArms(s.id(), s.cgm().size(), t0, t1, n1, n2, n3, food);
    }

    /** The twin harness's train/val engine pair on one predictor, with these food factors on both. */
    private record Engines(PredictionReplayEngine train, PredictionReplayEngine val) {
        static Engines of(HovorkaGlucosePredictionService predictor, HovorkaParameters base,
                          UserSettingsDTO settings, RapidInsulinIobParameters rapidIob,
                          List<Reading> trainCgm, List<Reading> valCgm, List<Event> events, Map<String, FoodFactor> foodFactors) {
            PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
            cfg.maxAnchors = MAX_ANCHORS;
            cfg.foodFactors = foodFactors;
            return new Engines(
                    new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, trainCgm, events, cfg),
                    new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, valCgm, events, cfg));
        }
    }

    private static DigitalTwinCalibrator.Result calibrate(Engines e, boolean fitAbsorptionSpeed) {
        DigitalTwinCalibrator.Config cfg = new DigitalTwinCalibrator.Config();
        cfg.fitAbsorptionSpeed = fitAbsorptionSpeed;
        return new DigitalTwinCalibrator(cfg).calibrate(e.train(), e.val());
    }

    /**
     * Food factors learned on the TRAIN window as {@link T1dUomFoodResponseGateTest} learns them: candidate meals
     * of at least {@link #MIN_MEAL_CARBS} in the window, its clean-meal filter, the learner over a 180-min Gamma
     * replay on the given twin scales, no fixed factors, normalization over the window's carbs. Every dish keyed
     * by tag counts (catalog match or not); the APPLIED ones are returned.
     */
    private static Food learnFood(List<Event> events, List<Reading> trainCgm, HovorkaGlucosePredictionService gamma,
                                  HovorkaParameters base, UserSettingsDTO settings,
                                  RapidInsulinIobParameters rapidIob, TwinScales twin) {
        long from = trainCgm.get(0).epochMs();
        long to = trainCgm.get(trainCgm.size() - 1).epochMs();
        Map<String, Double> carbsByDish = new HashMap<>();
        double totalCarbs = 0;
        List<CleanMealFilter.Meal> meals = new ArrayList<>();
        for (Event e : events) {
            if (!(e.carbs() > 0) || e.epochMs() < from || e.epochMs() > to) continue;
            totalCarbs += e.carbs();
            for (FoodShare share : e.foodShares()) carbsByDish.merge(share.foodKey(), share.carbs(), Double::sum);
            if (e.carbs() >= MIN_MEAL_CARBS) {
                meals.add(new CleanMealFilter.Meal(e.epochMs(), e.carbs(), e.foodShares(), e.rescue()));
            }
        }
        Map<String, List<Long>> clean = CleanMealFilter.teachingMeals(meals,
                T1dUomFoodResponseGateTest.context(events, trainCgm));

        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.horizonMin = FOOD_HORIZON_MIN;
        cfg.sampleHorizons = FOOD_SAMPLE_HORIZONS;
        PredictionReplayEngine engine = new PredictionReplayEngine(gamma, base, rapidIob, settings, USER,
                trainCgm, events, cfg);
        FoodResponseLearner.MealReplay replay = (meal, factors) -> engine.replayAt(meal, twin, factors).stream()
                .filter(x -> Double.isFinite(x.actual())).toList();
        Map<String, FoodFit> fits = clean.isEmpty() ? Map.of() : new FoodResponseLearner(replay)
                .learn(new FoodResponseLearner.Input(clean, Map.of(), carbsByDish, totalCarbs));

        Map<String, FoodFactor> applied = new TreeMap<>();
        fits.forEach((key, fit) -> {
            if (fit.status() == FoodStatus.APPLIED) applied.put(key, fit.factor());
        });
        int cleanMeals = clean.values().stream().mapToInt(List::size).sum();
        int fitted = (int) fits.values().stream().filter(f -> !f.heldOut().isEmpty()).count();
        return new Food(meals.size(), cleanMeals, fitted, applied);
    }
}
