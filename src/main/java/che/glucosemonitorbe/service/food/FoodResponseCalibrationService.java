package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.AbsorptionModel;
import che.glucosemonitorbe.hovorka.ActivityProvider;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.NotesActivityProvider;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Event;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.food.CleanMealFilter;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.MealReplay;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.CgmArtifactFilter;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.sick.SickProfile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * Switch C, nightly after the twin: learns each real user's per-food speed and strength from their
 * clean meals of the last 180 days, replayed with the twin's applied scales, and stores one row per food.
 * Does nothing unless switch C, the Gamma path and nutrition-aware prediction are all on (the live
 * forecast only carries food shares then). Computes outside any transaction; persists in one.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FoodResponseCalibrationService {

    static final int LOOKBACK_DAYS = 180;
    static final int NORMALIZATION_DAYS = 90;
    static final int HORIZON_MIN = 180;
    /** Smallest meal that may teach a food (the clean-meal filter checks it again). */
    static final double MIN_MEAL_CARBS = 15.0;
    /** Every 5 min over 0–180 min after the meal: the residuals the food fit is scored on. */
    static final int[] SAMPLE_HORIZONS = IntStream.rangeClosed(1, HORIZON_MIN / 5).map(i -> i * 5).toArray();
    private static final long DAY_MS = Duration.ofDays(1).toMillis();

    private final CgmReadingRepository cgmReadingRepository;
    private final NoteRepository noteRepository;
    private final UserRepository userRepository;
    private final UserFoodResponseRepository foodResponseRepository;
    private final FoodResponseService foodResponseService;
    private final DigitalTwinService digitalTwinService;
    private final DigitalTwinCalibrationService twinCalibration;
    private final HovorkaParameterService paramService;
    private final HovorkaOdeSolver odeSolver;
    private final DallaManGutModel gutModel;
    private final BasalInsulinResolver basalResolver;
    private final UserInsulinPreferencesService insulinPrefsService;
    private final UserSettingsService userSettingsService;
    private final FeatureToggleConfig toggles;
    private final PlatformTransactionManager transactionManager;

    /** One logged note on the replay clock, flattened into the event the replay sees (with its food shares). */
    record Logged(Note note, long epochMs, Event event) {}

    /** A user's last 180 days: notes on the user's wall clock, artifact-filtered CGM in mmol/L. */
    record Window(UUID userId, UserSettingsDTO settings, ZoneId zone, SickProfile sick, List<Note> notes,
                  List<Logged> logged, List<Reading> cgm, long nowMs) {}

    /** Seam so tests can stand in for the engine-backed replay; production always replays the real model. */
    BiFunction<Window, TwinScales, MealReplay> replayFactory = this::engineReplay;

    private boolean enabled() {
        return toggles.isPersonalFoodResponseEnabled() && toggles.isGammaAbsorptionEnabled()
                && toggles.isNutritionAwarePredictionEnabled();
    }

    /** Every real (non-seed) user; a failing user is logged and skipped. Returns the users with at least one fit. */
    public int calibrateAllRealUsers() {
        if (!enabled()) {
            log.debug("Personal food response off - skipping food calibration");
            return 0;
        }
        List<User> users = userRepository.findByEmailNotLike(DigitalTwinCalibrationService.SEED_EMAIL_PATTERN);
        int fitted = 0, failed = 0;
        for (User user : users) {
            try {
                if (calibrateUser(user.getId()) != null) fitted++;
            } catch (Exception e) {
                failed++;
                log.warn("Food-response calibration failed for user {}: {}", user.getId(), e.getMessage());
            }
        }
        log.info("Food-response batch (real users): total={}, fitted={}, failed={}", users.size(), fitted, failed);
        return fitted;
    }

    /**
     * Fits and stores one user's food factors. Null when the feature is off (nothing touched) or the
     * user has no clean meal (their rows are then removed). Without a keyed candidate meal the CGM is
     * never loaded (R24).
     */
    public Map<String, FoodFit> calibrateUser(UUID userId) {
        if (!enabled()) return null;
        Window w = load(userId);
        Map<String, List<Long>> clean = w == null ? Map.of() : CleanMealFilter.teachingMeals(meals(w), context(w));
        Map<String, FoodFit> fits = clean.isEmpty() ? Map.of() : learn(w, clean);
        persist(userId, fits);
        foodResponseService.invalidate(userId);
        log.info("Food-response calibration user={} -> {} food(s) with a clean meal", userId, fits.size());
        return fits.isEmpty() ? null : fits;
    }

    // -- Load ---------------------------------------------------------------------------------

    /**
     * The user's last 180 days; null, before any CGM is read, when no note is a keyed candidate meal
     * (at least {@link #MIN_MEAL_CARBS} g with a catalog-keyed food share): nothing could teach a food (R24).
     */
    private Window load(UUID userId) {
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        ZoneId zone = twinCalibration.resolveUserZone(settings, userId);
        Instant now = Instant.now();
        // Notes live on the user's wall clock, CGM on true UTC epochs (as in the twin's calibration).
        LocalDateTime nowWall = LocalDateTime.ofInstant(now, zone);
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(
                userId, nowWall.minusDays(LOOKBACK_DAYS), nowWall);
        List<Logged> logged = new ArrayList<>(notes.size());
        for (Note n : notes) {
            if (n.getTimestamp() == null) continue;
            List<FoodShare> shares = positive(n.getCarbs()) ? foodResponseService.sharesOf(n) : List.of();
            Event event = DigitalTwinCalibrationService.toEvent(n, zone).withFoodShares(shares);
            logged.add(new Logged(n, event.epochMs(), event));
        }
        boolean keyedCandidate = logged.stream().anyMatch(l -> candidate(l.note())
                && l.event().foodShares().stream().anyMatch(s -> s.foodKey() != null));
        if (!keyedCandidate) return null;
        long cutoffMs = now.minus(Duration.ofDays(LOOKBACK_DAYS)).toEpochMilli();
        List<Reading> cgm = new ArrayList<>();
        for (CgmReading r : CgmArtifactFilter.clean(cgmReadingRepository
                .findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(userId, cutoffMs))) {
            cgm.add(new Reading(r.getDateTimestamp(), r.getSgv() / GlucoseConversion.MGDL_PER_MMOL));
        }
        SickProfile sick = settings == null || settings.getSickProfile() == null
                ? SickProfile.EMPTY : settings.getSickProfile();
        return new Window(userId, settings, zone, sick, notes, logged, cgm, now.toEpochMilli());
    }

    // -- Clean-meal filter inputs -------------------------------------------------------------

    private static List<CleanMealFilter.Meal> meals(Window w) {
        List<CleanMealFilter.Meal> meals = new ArrayList<>();
        for (Logged l : w.logged()) {
            Note n = l.note();
            if (candidate(n)) {
                meals.add(new CleanMealFilter.Meal(
                        l.epochMs(), n.getCarbs(), l.event().foodShares(), l.event().rescue()));
            }
        }
        return meals;
    }

    /** A note big enough to be a teaching meal (the clean-meal filter checks the rest). */
    private static boolean candidate(Note n) {
        return n.getCarbs() != null && n.getCarbs() >= MIN_MEAL_CARBS && !n.isLongActing();
    }

    private static CleanMealFilter.Context context(Window w) {
        long[] carbs = epochs(w, n -> positive(n.getCarbs()));
        long[] boluses = epochs(w, n -> positive(n.getInsulin()) && !n.isLongActing());
        List<long[]> activity = new ArrayList<>();
        for (Logged l : w.logged()) {
            if (!l.note().isActivity()) continue;
            Integer minutes = l.note().getDurationMin();
            activity.add(new long[]{l.epochMs(), l.epochMs() + (minutes == null ? 0 : minutes) * 60_000L});
        }
        long[] cgm = w.cgm().stream().mapToLong(Reading::epochMs).sorted().toArray();
        return new CleanMealFilter.Context(carbs, boluses, activity,
                epoch -> w.sick().excludedFromLearning(PredictionReplayEngine.toLdt(epoch, w.zone())), cgm, w.nowMs());
    }

    private static long[] epochs(Window w, Predicate<Note> which) {
        return w.logged().stream().filter(l -> which.test(l.note())).mapToLong(Logged::epochMs).sorted().toArray();
    }

    // -- Learn --------------------------------------------------------------------------------

    private Map<String, FoodFit> learn(Window w, Map<String, List<Long>> clean) {
        // Neutral when the twin is not applied: a rejected twin's scales are not what live forecasts use.
        TwinScales active = digitalTwinService.activeScales(w.userId()).orElse(TwinScales.neutral());
        // Live applies the person-wide speed only with switch B and Gamma on; a stored one is stale otherwise.
        boolean speed = toggles.isTwinAbsorptionSpeedEnabled() && toggles.isGammaAbsorptionEnabled();
        TwinScales scales = speed ? active
                : new TwinScales(active.isfScale(), active.agScale(), 1.0, active.egpScale());
        Map<String, Double> carbs90ByFood = new HashMap<>();
        double totalCarbs90 = 0;
        long from = w.nowMs() - NORMALIZATION_DAYS * DAY_MS;
        for (Logged l : w.logged()) {
            if (!positive(l.note().getCarbs()) || l.epochMs() < from) continue;
            totalCarbs90 += l.note().getCarbs();
            for (FoodShare s : l.event().foodShares()) {
                if (s.foodKey() != null) carbs90ByFood.merge(s.foodKey(), s.carbs(), Double::sum);
            }
        }
        FoodResponseLearner.Input in = new FoodResponseLearner.Input(
                clean, foodResponseService.appliedFactors(w.userId()), carbs90ByFood, totalCarbs90);
        return new FoodResponseLearner(replayFactory.apply(w, scales)).learn(in);
    }

    /**
     * The real replay: the raw model on the Gamma kernel, anchored at the meal, 5…180 min, on healthy
     * settings. Per meal it returns the same samples in the same order for any factors (the fit relies on it).
     */
    private MealReplay engineReplay(Window w, TwinScales scales) {
        UUID userId = w.userId();
        HovorkaGlucosePredictionService predictor = new HovorkaGlucosePredictionService(
                paramService, odeSolver, basalResolver, insulinPrefsService, gutModel,
                userSettingsService, PredictionResidualProvider.NONE);
        predictor.setGammaAbsorptionEnabled(true);   // food factors act only in the Gamma kernel
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.horizonMin = HORIZON_MIN;
        cfg.sampleHorizons = SAMPLE_HORIZONS;
        cfg.basalDurationHours = insulinPrefsService.getLongActingDurationHours(userId);
        cfg.curveByCode = insulinPrefsService.rapidCurveByCode(userId);
        ActivityProvider activity = toggles.isActivityLoggingEnabled()
                ? NotesActivityProvider.fromNotes(w.notes()) : ActivityProvider.NONE;
        UserSettingsDTO replaySettings = w.settings() == null ? null : w.settings().withSickProfile(SickProfile.EMPTY);
        PredictionReplayEngine engine = new PredictionReplayEngine(predictor, paramService.buildRawForUser(userId),
                insulinPrefsService.getRapidIobParameters(userId), replaySettings, userId, w.cgm(),
                w.logged().stream().map(Logged::event).toList(), cfg, activity, w.zone());
        return (meal, factors) -> engine.replayAt(meal, scales, factors).stream()
                .filter(s -> Double.isFinite(s.actual())).toList();
    }

    // -- Persist ------------------------------------------------------------------------------

    /** Upserts one row per food and removes the user's other rows, in one transaction. */
    private void persist(UUID userId, Map<String, FoodFit> fits) {
        LocalDateTime now = LocalDateTime.now();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            Set<Long> kept = new HashSet<>();
            for (FoodFit fit : fits.values()) {
                Long foodId = foodId(fit.foodKey());
                if (foodId == null) continue;
                foodResponseRepository.save(UserFoodResponse.builder()
                        .userId(userId).foodId(foodId)
                        .absorptionModel(AbsorptionModel.GAMMA.name())
                        .speedScale(fit.factor().speed()).strengthScale(fit.factor().strength())
                        .cleanMeals(fit.cleanMeals())
                        .maeCatalog(nanToNull(fit.maeCatalog())).maePersonal(nanToNull(fit.maePersonal()))
                        .status(fit.status()).updatedAt(now)
                        .build());
                kept.add(foodId);
            }
            // NOT IN with an empty list is invalid: no food left means every row goes.
            if (kept.isEmpty()) foodResponseRepository.deleteByUserId(userId);
            else foodResponseRepository.deleteByUserIdAndFoodIdNotIn(userId, kept);
        });
    }

    private static Long foodId(String key) {
        try {
            return Long.parseLong(key);
        } catch (NumberFormatException e) {
            log.warn("Food-response calibration: food key '{}' is not a catalog id - not stored", key);
            return null;
        }
    }

    private static boolean positive(Double v) {
        return v != null && v > 0;
    }

    private static Double nanToNull(double v) {
        return Double.isNaN(v) ? null : v;
    }
}
