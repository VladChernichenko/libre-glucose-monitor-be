package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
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
import che.glucosemonitorbe.service.CgmArtifactFilter;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Gate C report (switch C, per-food factors) on the T1D-UOM (Manchester) cohort, with the dish tag as the
 * food key. Per subject, on the Gamma kernel as live runs with switch C on:
 * <ol>
 *   <li>the twin is calibrated as in {@link T1dUomCalibrationValidationTest} (earlier 80 % fits, later 20 %
 *       scores; switch B held at {@code -Duom.speed}); its applied scales (or neutral) are used below;</li>
 *   <li>food factors are learned on the twin's TRAIN window only: clean meals (no activity, no sick time),
 *       then the learner with leave-one-meal-out over a 180-min replay;</li>
 *   <li>gate line 1 is scored on the VAL window, out of selection: the APPLIED catalog-matched dishes'
 *       clean VAL meals, 180-min replay at catalog vs the train-learned factor (the train leave-one-out
 *       number, which passes by construction, is printed as context only);</li>
 *   <li>gate line 3 is scored on the VAL window: the default 30/60/90/120-min replay with the APPLIED
 *       catalog-matched dishes' factors vs none.</li>
 * </ol>
 * The gate lines judge dishes whose tag matches a catalog food ({@code -Dcatalog.jdbc}); unmatched dishes
 * are context. A report, not a check: it asserts only that a subject was processed, a FAIL line goes to the
 * owner and switch C stays off.
 *
 * <p>Run: {@code ./gradlew cleanTest test --tests '*T1dUomFoodResponseGateTest' -Duom.dir=/path/to/dataset
 * -Dcatalog.jdbc=jdbc:postgresql://localhost:5432/glucose_monitor}.</p>
 */
class T1dUomFoodResponseGateTest {

    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-0000000000d3");
    private static final double TRAIN_FRACTION = 0.8;
    private static final int MIN_CGM = 500;
    private static final int MAX_ANCHORS = 200;
    /** A meal that may teach a food, and the size a meal must reach to count toward a repeated dish. */
    private static final double MIN_MEAL_CARBS = 15.0;
    /** A dish eaten at least this often (meals of at least {@link #MIN_MEAL_CARBS}) is "repeated". */
    private static final int REPEATED_MEALS = 3;
    /** The food fit's replay: anchored at the meal, every 5 min over 0–180 min (as the nightly food calibration). */
    private static final int FOOD_HORIZON_MIN = 180;
    private static final int[] FOOD_SAMPLE_HORIZONS =
            IntStream.rangeClosed(1, FOOD_HORIZON_MIN / 5).map(i -> i * 5).toArray();

    @Test
    void reportsGateCForPerFoodFactors() throws Exception {
        Path root = Path.of(System.getProperty("uom.dir", ""));
        Assumptions.assumeTrue(!root.toString().isBlank() && Files.isDirectory(root.resolve("Glucose Data")),
                "T1D-UOM dataset not present - set -Duom.dir=... to run");
        FoodCatalog catalog = catalog(System.getProperty("catalog.jdbc"));
        boolean speed = Boolean.getBoolean("uom.speed");

        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService predictor = new HovorkaGlucosePredictionService(
                mock(HovorkaParameterService.class), new HovorkaOdeSolver(gut), new BasalInsulinResolver(),
                mock(UserInsulinPreferencesService.class), gut,
                mock(UserSettingsService.class), PredictionResidualProvider.NONE);
        predictor.setGammaAbsorptionEnabled(true);   // twin and food fit both on Gamma, as live with switch C on
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);

        long started = System.nanoTime();
        List<FoodGateReport.SubjectResult> results = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (T1dUomDataset.Subject s : T1dUomDataset.loadAll(root, catalog)) {
            if (s.cgm().size() < MIN_CGM) {
                skipped.add(String.format("%s skipped: %d CGM readings in logged window", s.id(), s.cgm().size()));
                continue;
            }
            long t0 = System.nanoTime();
            results.add(subject(s, predictor, rapidIob, catalog, speed));
            System.out.printf("[gate C] subject %s done in %.0f s%n", s.id(), (System.nanoTime() - t0) / 1e9);
        }
        System.out.print(FoodGateReport.render(results, skipped, catalog != null, speed));
        System.out.printf("[gate C] runtime %.0f s%n", (System.nanoTime() - started) / 1e9);
        assertThat(results).isNotEmpty();
    }

    @Test
    void cleanMealCoverageUsesArtifactFilteredCgm() {   // C14: as production, a sensor V-glitch is not coverage
        long t = 1_700_000_000_000L;
        double[] mmol = {10.0, 10.0, 7.5, 10.0, 10.0};   // 7.5 drops 2.5 in 5 min and snaps back: an artifact
        List<Reading> cgm = new ArrayList<>();
        for (int i = 0; i < mmol.length; i++) cgm.add(new Reading(t + i * 300_000L, mmol[i]));

        assertThat(context(List.of(), cgm).cgmEpochs())
                .containsExactly(t, t + 300_000L, t + 900_000L, t + 1_200_000L);
    }

    /** Read-only catalog from the given JDBC URL, or null when none is set. */
    private static FoodCatalog catalog(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) return null;
        return new FoodCatalog(new FoodCatalogRepository(new JdbcTemplate(new DriverManagerDataSource(jdbcUrl))));
    }

    private static FoodGateReport.SubjectResult subject(T1dUomDataset.Subject s,
                                                        HovorkaGlucosePredictionService predictor,
                                                        RapidInsulinIobParameters rapidIob,
                                                        FoodCatalog catalog, boolean speed) {
        HovorkaParameters base = T1dUomCalibrationValidationTest.personalParams(s.profile());
        UserSettingsDTO settings = T1dUomCalibrationValidationTest.personalSettings(s.profile());
        int boundary = (int) Math.floor(s.cgm().size() * TRAIN_FRACTION);
        List<Reading> trainCgm = s.cgm().subList(0, boundary);
        List<Reading> valCgm = s.cgm().subList(boundary, s.cgm().size());

        // 1) Twin, as T1dUomCalibrationValidationTest.learnsSettingsAndScoresTwinOutOfSample.
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.maxAnchors = MAX_ANCHORS;
        PredictionReplayEngine train = new PredictionReplayEngine(predictor, base, rapidIob, settings, USER,
                trainCgm, s.events(), cfg);
        PredictionReplayEngine val = new PredictionReplayEngine(predictor, base, rapidIob, settings, USER,
                valCgm, s.events(), cfg);
        DigitalTwinCalibrator.Config twinCfg = new DigitalTwinCalibrator.Config();
        twinCfg.fitAbsorptionSpeed = speed;
        DigitalTwinCalibrator.Result twin = new DigitalTwinCalibrator(twinCfg).calibrate(train, val);
        TwinScales used = twin.improved() ? twin.scales() : TwinScales.neutral();

        // 2) Food factors, learned on the TRAIN window only.
        long trainStart = trainCgm.get(0).epochMs();
        long trainEnd = trainCgm.get(trainCgm.size() - 1).epochMs();
        Map<String, Integer> mealsByDish = new TreeMap<>();
        Map<String, Double> carbsByDish = new HashMap<>();
        double totalCarbs = 0;
        for (Event e : s.events()) {
            if (!(e.carbs() > 0) || e.epochMs() < trainStart || e.epochMs() > trainEnd) continue;
            totalCarbs += e.carbs();
            for (FoodShare share : e.foodShares()) carbsByDish.merge(share.foodKey(), share.carbs(), Double::sum);
            if (e.carbs() >= MIN_MEAL_CARBS) {
                for (FoodShare share : e.foodShares()) mealsByDish.merge(share.foodKey(), 1, Integer::sum);
            }
        }
        List<CleanMealFilter.Meal> meals = meals(s.events(), trainStart, trainEnd);
        Map<String, List<Long>> clean = CleanMealFilter.teachingMeals(meals, context(s.events(), trainCgm));

        PredictionReplayEngine foodEngine = foodEngine(predictor, base, settings, rapidIob, trainCgm, s.events());
        FoodResponseLearner.MealReplay replay = (meal, factors) -> finite(foodEngine.replayAt(meal, used, factors));
        Map<String, FoodFit> fits = clean.isEmpty() ? Map.of() : new FoodResponseLearner(replay)
                .learn(new FoodResponseLearner.Input(clean, Map.of(), carbsByDish, totalCarbs));

        List<FoodGateReport.Dish> dishes = new ArrayList<>();
        Map<String, FoodFactor> applied = new TreeMap<>();
        for (Map.Entry<String, Integer> d : mealsByDish.entrySet()) {
            if (d.getValue() < REPEATED_MEALS) continue;
            String key = d.getKey();
            FoodCatalog.Match match = catalog == null ? null : catalog.findExact(T1dUomDataset.dishOf(key));
            FoodFit fit = fits.get(key);
            dishes.add(new FoodGateReport.Dish(key, match != null, match == null ? null : match.gi(),
                    d.getValue(), clean.getOrDefault(key, List.of()).size(), fit));
            if (match != null && fit != null && fit.status() == FoodStatus.APPLIED) applied.put(key, fit.factor());
        }

        // 3) Gate line 3 on the VAL window: APPLIED matched dishes' factors vs none, on the twin's scales.
        List<AnchorSample> without = val.replay(used);
        List<AnchorSample> with = without;
        if (!applied.isEmpty()) {
            PredictionReplayEngine.Config withCfg = new PredictionReplayEngine.Config();
            withCfg.maxAnchors = MAX_ANCHORS;
            withCfg.foodFactors = applied;
            with = new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, valCgm, s.events(), withCfg)
                    .replay(used);
        }
        // 4) Gate line 1 out of selection: clean VAL meals of the APPLIED matched dishes.
        List<FoodGateReport.ValDish> line1 = applied.isEmpty() ? List.of()
                : valMeals(s.events(), valCgm, applied, foodEngine(predictor, base, settings, rapidIob, valCgm, s.events()), used);
        int cleanMeals = clean.values().stream().mapToInt(List::size).sum();
        return new FoodGateReport.SubjectResult(s.id(), s.cgm().size(), twin, meals.size(), cleanMeals,
                dishes, without, with, line1);
    }

    /**
     * Each APPLIED matched dish's clean VAL meals (same clean-meal rules as train, on the VAL CGM), replayed over
     * 180 min on the twin's scales at catalog ({@code Map.of()}) and at the dish's train-learned factor. A meal
     * whose replay has no sample is not scored.
     */
    private static List<FoodGateReport.ValDish> valMeals(List<Event> events, List<Reading> valCgm,
                                                         Map<String, FoodFactor> applied,
                                                         PredictionReplayEngine engine, TwinScales used) {
        long valStart = valCgm.get(0).epochMs();
        long valEnd = valCgm.get(valCgm.size() - 1).epochMs();
        Map<String, List<Long>> clean = CleanMealFilter.teachingMeals(meals(events, valStart, valEnd),
                context(events, valCgm));
        List<FoodGateReport.ValDish> out = new ArrayList<>();
        applied.forEach((key, factor) -> {
            List<Long> dishMeals = clean.getOrDefault(key, List.of());
            List<FoodResponseLearner.HeldOut> scored = new ArrayList<>();
            for (long meal : dishMeals) {
                List<AnchorSample> catalog = finite(engine.replayAt(meal, used, Map.of()));
                List<AnchorSample> personal = finite(engine.replayAt(meal, used, Map.of(key, factor)));
                if (!catalog.isEmpty() && !personal.isEmpty()) {
                    scored.add(new FoodResponseLearner.HeldOut(meal, catalog, personal));
                }
            }
            out.add(new FoodGateReport.ValDish(key, dishMeals.size(), scored));
        });
        return out;
    }

    /** Candidate meals (carbs of at least {@link #MIN_MEAL_CARBS}) logged in [from, to], with their shares. */
    private static List<CleanMealFilter.Meal> meals(List<Event> events, long from, long to) {
        List<CleanMealFilter.Meal> out = new ArrayList<>();
        for (Event e : events) {
            if (e.carbs() >= MIN_MEAL_CARBS && e.epochMs() >= from && e.epochMs() <= to) {
                out.add(new CleanMealFilter.Meal(e.epochMs(), e.carbs(), e.foodShares(), e.rescue()));
            }
        }
        return out;
    }

    /** Clean-meal context on one CGM window: every carb entry and rapid bolus, no activity or sick time,
     *  CGM coverage on artifact-filtered readings (as production), "now" at the window's last reading. */
    static CleanMealFilter.Context context(List<Event> events, List<Reading> cgm) {
        return new CleanMealFilter.Context(
                epochs(events, e -> e.carbs() > 0),
                epochs(events, e -> e.insulin() > 0 && !e.longActing()),
                List.of(), epoch -> false,
                cleanEpochs(cgm), cgm.get(cgm.size() - 1).epochMs());
    }

    /** Epochs of the readings {@link CgmArtifactFilter} keeps; it takes entities, so each reading is converted. */
    private static long[] cleanEpochs(List<Reading> cgm) {
        List<CgmReading> raw = cgm.stream().map(r -> CgmReading.builder().dateTimestamp(r.epochMs())
                .sgv((int) Math.round(r.mmol() * GlucoseConversion.MGDL_PER_MMOL)).build()).toList();
        return CgmArtifactFilter.clean(raw).stream().mapToLong(CgmReading::getDateTimestamp).sorted().toArray();
    }

    /** The food fit's engine on one CGM window: anchored at a meal, every 5 min over 0-180 min. */
    private static PredictionReplayEngine foodEngine(HovorkaGlucosePredictionService predictor, HovorkaParameters base,
                                                     UserSettingsDTO settings, RapidInsulinIobParameters rapidIob,
                                                     List<Reading> cgm,
                                                     List<Event> events) {
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.horizonMin = FOOD_HORIZON_MIN;
        cfg.sampleHorizons = FOOD_SAMPLE_HORIZONS;
        return new PredictionReplayEngine(predictor, base, rapidIob, settings, USER, cgm, events, cfg);
    }

    private static List<AnchorSample> finite(List<AnchorSample> samples) {
        return samples.stream().filter(x -> Double.isFinite(x.actual())).toList();
    }

    private static long[] epochs(List<Event> events, Predicate<Event> which) {
        return events.stream().filter(which).mapToLong(Event::epochMs).sorted().toArray();
    }
}
