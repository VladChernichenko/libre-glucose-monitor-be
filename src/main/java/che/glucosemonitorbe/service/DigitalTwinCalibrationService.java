package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.TwinScaleReset;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.WindowScaleFitter;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.food.FoodResponseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Orchestrates the nightly digital-twin calibration for a user: loads their CGM + notes history,
 * replays the Hovorka model over it, fits {@link DigitalTwinCalibrator scales + a residual grid}
 * against the predicted-vs-actual error, and persists a {@link UserDigitalTwin}.
 *
 * <p>The twin only becomes {@code applied} (active for predictions) when it beats the un-calibrated
 * model on a held-out validation window - otherwise the record is stored with {@code applied=false}
 * for observability and predictions are left unchanged.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DigitalTwinCalibrationService {

    /** How much history to calibrate on. */
    private static final int LOOKBACK_DAYS = 30;
    /** Fraction of the window used to fit; the remainder scores accuracy out-of-sample. */
    private static final double TRAIN_FRACTION = 0.8;
    /** Skip users with fewer CGM readings than this - not enough signal to fit against. */
    private static final int MIN_CGM_READINGS = 200;
    private static final double MGDL_PER_MMOL = che.glucosemonitorbe.domain.GlucoseConversion.MGDL_PER_MMOL;

    private static final String MACRO_FMT = "\"%s\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)";

    private final CgmReadingRepository cgmReadingRepository;
    private final NoteRepository noteRepository;
    private final UserRepository userRepository;
    private final UserDigitalTwinRepository twinRepository;
    private final che.glucosemonitorbe.repository.UserInsulinCurveRepository insulinCurveRepository;
    private final che.glucosemonitorbe.repository.GlycemicEventRepository glycemicEventRepository;

    private final HovorkaParameterService paramService;
    private final HovorkaOdeSolver odeSolver;
    private final DallaManGutModel gutModel;
    private final BasalInsulinResolver basalResolver;
    private final UserInsulinPreferencesService insulinPrefsService;
    private final UserSettingsService userSettingsService;

    private final DigitalTwinService digitalTwinService;
    private final FeatureToggleConfig featureToggleConfig;
    /** Stores a fit, unless a coefficient change overtook it. */
    private final TwinScaleReset twinScaleReset;

    /** Switch C: last night's food factors for the replay. Field-injected so that tests may build
     *  the service with {@code new}. */
    @Autowired(required = false)
    private FoodResponseService foodResponseService;

    /** Where the per-window scales go. Field-injected, as above. */
    @Autowired
    TwinWindowScaleRepository windowScaleRepository;

    /** Seam so tests can stand in for the window fit. */
    WindowScaleFitter windowScaleFitter = new WindowScaleFitter();

    /** Seam so tests can stand in for the fitter; production always builds a fresh one. */
    java.util.function.Supplier<DigitalTwinCalibrator> calibratorFactory = null;

    private DigitalTwinCalibrator newCalibrator(DigitalTwinCalibrator.Config cfg) {
        return calibratorFactory != null ? calibratorFactory.get() : new DigitalTwinCalibrator(cfg);
    }

    /** Fits the absorption speed only with switch B and the Gamma kernel it scales both on. */
    DigitalTwinCalibrator.Config calibratorConfig() {
        DigitalTwinCalibrator.Config cfg = new DigitalTwinCalibrator.Config();
        cfg.fitAbsorptionSpeed = featureToggleConfig.isTwinAbsorptionSpeedEnabled()
                && featureToggleConfig.isGammaAbsorptionEnabled();
        return cfg;
    }

    /**
     * Seed users are non-loginable AZT1D dataset fixtures ({@code azt1d-subject-N@dataset.local}) -
     * excluded from real-user batches so we never spend the nightly compute budget calibrating them.
     */
    public static final String SEED_EMAIL_PATTERN = "azt1d-subject-%@dataset.local";

    /** Aggregate outcome of a batch calibration pass. */
    public record BatchSummary(int totalUsers, int attempted, int applied, int skipped, int failed) {}

    /**
     * Calibrate every real (non-seed) user. Nightly entry point and on-demand backfill trigger.
     * No-op (empty summary) unless the {@code digital-twin-enabled} feature flag is on.
     */
    public BatchSummary calibrateAllRealUsers() {
        if (!featureToggleConfig.isDigitalTwinEnabled()) {
            log.debug("Digital twin disabled - skipping real-user calibration");
            return new BatchSummary(0, 0, 0, 0, 0);
        }
        List<User> users = userRepository.findByEmailNotLike(SEED_EMAIL_PATTERN);
        int attempted = 0, applied = 0, skipped = 0, failed = 0;
        for (User user : users) {
            try {
                DigitalTwinCalibrator.Result r = calibrateUser(user.getId());
                if (r == null) {
                    skipped++;   // feature off mid-run or not enough CGM history to attempt a fit
                } else {
                    attempted++;
                    if (r.improved()) applied++;
                }
            } catch (Exception e) {
                failed++;
                log.warn("Digital-twin calibration failed for user {}: {}", user.getId(), e.getMessage());
            }
        }
        BatchSummary summary = new BatchSummary(users.size(), attempted, applied, skipped, failed);
        log.info("Digital-twin batch (real users): total={}, attempted={}, applied={}, "
                + "skipped(insufficient data)={}, failed={}",
                summary.totalUsers(), attempted, applied, skipped, failed);
        return summary;
    }

    /**
     * Calibrate one user and persist the outcome. Returns the calibration result, or {@code null}
     * when the feature is disabled or the user lacks enough data to attempt a fit.
     *
     * <p>Not transactional: the fit takes long, and only its outcome is written, by
     * {@link TwinScaleReset#writeIfCurrent}: the twin with its window scales, then the insulin curve.
     */
    public DigitalTwinCalibrator.Result calibrateUser(UUID userId) {
        if (!featureToggleConfig.isDigitalTwinEnabled()) return null;

        // The user's clock. notes.timestamp holds local wall time; cgm_readings.date_timestamp holds
        // true UTC epochs. Everything below is reconciled onto the user's LOCAL wall clock, because
        // the replay drives the same predictor the live dashboard drives and the live path is fed
        // client local time - which also makes the fitted hour-of-day a local hour, matching the
        // hour the residual grid is applied at. Unknown offset falls back to UTC (audit F26/F27).
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        java.time.ZoneId userZone = resolveUserZone(settings, userId);

        LocalDateTime now = LocalDateTime.now();
        long cutoffMs = Instant.now().minus(java.time.Duration.ofDays(LOOKBACK_DAYS)).toEpochMilli();
        // Note bounds live on the user's wall clock, or a UTC+N user's most recent N hours of notes
        // sort after "now" and are silently dropped from the fit.
        LocalDateTime nowUserWall = LocalDateTime.ofInstant(Instant.now(), userZone);
        LocalDateTime windowStart = nowUserWall.minusDays(LOOKBACK_DAYS);

        // -- Load CGM ----------------------------------------------------------
        List<CgmReading> readings = CgmArtifactFilter.clean(cgmReadingRepository
                .findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(userId, cutoffMs));
        if (readings.size() < MIN_CGM_READINGS) {
            log.debug("User {}: only {} CGM readings in last {}d - skipping calibration",
                    userId, readings.size(), LOOKBACK_DAYS);
            return null;
        }
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>(readings.size());
        for (CgmReading r : readings) {
            if (r.getSgv() == null || r.getDateTimestamp() == null) continue;
            cgm.add(new PredictionReplayEngine.Reading(r.getDateTimestamp(), r.getSgv() / MGDL_PER_MMOL));
        }
        // Down-weight (exclude) windows the user's log doesn't explain, so an unlogged/mis-logged event
        // can't bias the fit - unless doing so would starve the fit of data.
        List<PredictionReplayEngine.TimeRange> flagged = flaggedWindows(userId, userZone);
        cgm = excludeFlaggedWindows(userId, cgm, flagged);

        // Sick time (and its 6 h tail) is never learned from: sick-day resistance would otherwise be
        // remembered as normal. Unconditional - too little healthy data means no fit at all.
        SickProfile sick = settings == null || settings.getSickProfile() == null
                ? SickProfile.EMPTY : settings.getSickProfile();
        cgm.removeIf(r -> sick.excludedFromLearning(PredictionReplayEngine.toLdt(r.epochMs(), userZone)));
        if (cgm.size() < MIN_CGM_READINGS) {
            log.info("User {}: only {} healthy CGM readings left after excluding sick time - skipping calibration",
                    userId, cgm.size());
            return null;
        }
        // Replays run on healthy settings so no replayed dose is priced with a sick multiplier.
        UserSettingsDTO replaySettings = settings == null ? null : settings.withSickProfile(SickProfile.EMPTY);

        // -- Load events (meals / boluses / basal) -------------------------------
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(userId, windowStart, nowUserWall);
        List<PredictionReplayEngine.Event> events = new ArrayList<>(notes.size());
        boolean nutritionAware = featureToggleConfig.isNutritionAwarePredictionEnabled();
        // Switch C: the replay applies last night's APPLIED food factors, as the live forecast does
        // (which carries food shares only with nutrition-aware prediction on).
        boolean foodFactors = foodResponseService != null && featureToggleConfig.isPersonalFoodResponseEnabled()
                && featureToggleConfig.isGammaAbsorptionEnabled() && nutritionAware;
        for (Note n : notes) {
            if (n.getTimestamp() == null) continue;
            PredictionReplayEngine.Event event = toEvent(n, userZone);
            if (foodFactors) event = event.withFoodShares(foodResponseService.sharesOf(n));
            // The live forecast only reads GI and macros when nutrition-aware prediction is on;
            // the replay must see the same meals it does.
            events.add(nutritionAware ? event : event.withoutNutrition());
        }

        // -- Build raw predictor + base params + one-time IOB/settings snapshot --
        HovorkaParameters baseParams = paramService.buildRawForUser(userId);
        RapidInsulinIobParameters rapidIob = insulinPrefsService.getRapidIobParameters(userId);
        HovorkaGlucosePredictionService rawPredictor = new HovorkaGlucosePredictionService(
                paramService, odeSolver, basalResolver, insulinPrefsService, gutModel,
                userSettingsService, PredictionResidualProvider.NONE);
        // One config per run: the replay runs the Gamma kernel exactly when the fit is asked for the
        // absorption speed (switch B and Gamma) or food factors apply (switch C), which act only there.
        DigitalTwinCalibrator.Config calibratorCfg = calibratorConfig();
        rawPredictor.setGammaAbsorptionEnabled(calibratorCfg.fitAbsorptionSpeed || foodFactors);

        // -- Temporal split: fit on the earlier part, score on the later part ----
        int boundary = (int) Math.floor(cgm.size() * TRAIN_FRACTION);
        List<PredictionReplayEngine.Reading> trainCgm = cgm.subList(0, boundary);
        List<PredictionReplayEngine.Reading> valCgm   = cgm.subList(boundary, cgm.size());

        // Replay accounts for logged activity so calibration isn't biased by exercise-driven moves.
        che.glucosemonitorbe.hovorka.ActivityProvider activity =
                featureToggleConfig.isActivityLoggingEnabled()
                        ? che.glucosemonitorbe.hovorka.NotesActivityProvider.fromNotes(notes)
                        : che.glucosemonitorbe.hovorka.ActivityProvider.NONE;

        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.basalDurationHours = insulinPrefsService.getLongActingDurationHours(userId);
        cfg.curveByCode = insulinPrefsService.rapidCurveByCode(userId);
        if (foodFactors) cfg.foodFactors = foodResponseService.appliedFactors(userId);
        cfg.unexplained = flagged;
        boolean proposals = featureToggleConfig.isTwinProposalsEnabled();
        cfg.labelReliableEvents = proposals;
        PredictionReplayEngine train = new PredictionReplayEngine(
                rawPredictor, baseParams, rapidIob, replaySettings, userId, trainCgm, events, cfg, activity, userZone);
        PredictionReplayEngine val = new PredictionReplayEngine(
                rawPredictor, baseParams, rapidIob, replaySettings, userId, valCgm, events, cfg, activity, userZone);

        // -- Fit -----------------------------------------------------------------
        DigitalTwinCalibrator.Result result = newCalibrator(calibratorCfg).calibrate(train, val);

        // -- Activity gains: fitted against the scales live forecasts will actually use - the
        // twin's when it is applied, neutral when it is not (live then runs the raw model).
        DigitalTwinCalibrator.ActivityFit activityFit = null;
        if (activity != che.glucosemonitorbe.hovorka.ActivityProvider.NONE) {
            long trainEndMs = trainCgm.isEmpty() ? Long.MIN_VALUE : trainCgm.get(trainCgm.size() - 1).epochMs();
            int activityCount = (int) notes.stream()
                    .filter(n -> n.isActivity() && n.getTimestamp() != null
                            && PredictionReplayEngine.toEpochMs(n.getTimestamp(), userZone) <= trainEndMs)
                    .count();
            TwinScales fixed = result.improved() ? result.scales() : TwinScales.neutral();
            activityFit = newCalibrator(calibratorCfg).fitActivity(train, val, fixed, activityCount);
        }

        List<TwinWindowScale> windowRows = proposals ? windowScales(userId, result, train, val, now) : List.of();
        che.glucosemonitorbe.entity.UserInsulinCurve curve = null;
        if (featureToggleConfig.isPersonalInsulinCurveEnabled()) {
            try {
                curve = fitPersonalInsulinCurve(userId, result, rawPredictor, baseParams, replaySettings, trainCgm,
                        valCgm, events, cfg.basalDurationHours, activity, userZone, now);
            } catch (RuntimeException e) {
                log.warn("Insulin-curve fit failed for user {}: {}", userId, e.getMessage());
            }
        }

        DigitalTwinCalibrator.ActivityFit fittedActivity = activityFit;
        Runnable write = () -> {
            persist(userId, result, fittedActivity, now);
            if (proposals) windowScaleRepository.replace(userId, windowRows);
        };
        if (!twinScaleReset.writeIfCurrent(userId, settings, write)) {
            log.info("Digital-twin calibration user={} discarded: coefficients changed during the fit", userId);
            return result;
        }
        digitalTwinService.invalidate(userId);
        if (curve != null) storeInsulinCurve(userId, settings, curve);
        log.info("Digital-twin calibration user={} -> {} (isf×{}, aG×{}, tMaxG×{})",
                userId, result.status(),
                round(result.scales().isfScale()), round(result.scales().agScale()),
                round(result.scales().tMaxGScale()));
        return result;
    }

    /** In a transaction of its own, so that a failure cannot take the twin just stored with it. */
    private void storeInsulinCurve(UUID userId, UserSettingsDTO fittedOn,
                                   che.glucosemonitorbe.entity.UserInsulinCurve curve) {
        try {
            twinScaleReset.writeIfCurrent(userId, fittedOn, () -> insulinCurveRepository.save(curve));
        } catch (RuntimeException e) {
            log.warn("Storing the insulin curve failed for user {}: {}", userId, e.getMessage());
        }
    }

    /**
     * The per-window scales of this fit, to replace the user's earlier ones: none when the twin is not applied
     * or the window fit fails, so that no rows outlive the day-wide fit they were made under. A
     * failed window fit is logged and leaves the day-wide calibration in place.
     */
    private List<TwinWindowScale> windowScales(UUID userId, DigitalTwinCalibrator.Result result,
                                               PredictionReplayEngine train, PredictionReplayEngine val,
                                               LocalDateTime now) {
        List<TwinWindowScale> rows = List.of();
        if (result.improved()) {
            try {
                rows = windowScaleFitter.fit(train, val, result.scales()).entrySet().stream()
                        .map(e -> TwinWindowScale.builder()
                                .userId(userId)
                                .mealWindow(e.getKey())
                                .isfScale(e.getValue().isfScale())
                                .isfEvents(e.getValue().isfEvents())
                                .agScale(e.getValue().agScale())
                                .agEvents(e.getValue().agEvents())
                                .fittedAt(now)
                                .build())
                        .toList();
            } catch (RuntimeException e) {
                log.warn("Window-scale fit failed for user {}: {}", userId, e.getMessage());
            }
        }
        return rows;
    }

    /** Horizon of the insulin-curve replay [min]: long enough to see a rapid insulin's tail. */
    static final int CURVE_HORIZON_MIN = 240;

    /**
     * Insulin-curve stage: fit the personal peak / duration of the user's current rapid insulin on
     * top of the twin just fitted, and return the row to store. Runs on its own replay pair - a 4-hour
     * horizon, and catalog curves as the base the fit reshapes.
     */
    private che.glucosemonitorbe.entity.UserInsulinCurve fitPersonalInsulinCurve(
            UUID userId, DigitalTwinCalibrator.Result result, HovorkaGlucosePredictionService rawPredictor,
            HovorkaParameters baseParams, UserSettingsDTO settings,
            List<PredictionReplayEngine.Reading> trainCgm, List<PredictionReplayEngine.Reading> valCgm,
            List<PredictionReplayEngine.Event> events, double basalDurationHours,
            che.glucosemonitorbe.hovorka.ActivityProvider activity, java.time.ZoneId userZone, LocalDateTime now) {
        String code = insulinPrefsService.currentRapidCode(userId);
        RapidInsulinIobParameters catalog = insulinPrefsService.getCatalogRapidIobParameters(userId);

        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.horizonMin = CURVE_HORIZON_MIN;
        cfg.sampleHorizons = new int[]{60, 120, 180, 240};
        cfg.basalDurationHours = basalDurationHours;
        cfg.curveByCode = insulinPrefsService.catalogCurveByCode(userId);
        PredictionReplayEngine train = new PredictionReplayEngine(
                rawPredictor, baseParams, catalog, settings, userId, trainCgm, events, cfg, activity, userZone);
        PredictionReplayEngine val = new PredictionReplayEngine(
                rawPredictor, baseParams, catalog, settings, userId, valCgm, events, cfg, activity, userZone);

        long trainEndMs = trainCgm.isEmpty() ? Long.MIN_VALUE : trainCgm.get(trainCgm.size() - 1).epochMs();
        int doseCount = (int) events.stream()
                .filter(e -> e.correction() && e.epochMs() <= trainEndMs)
                .filter(e -> e.insulinCode() == null || e.insulinCode().equalsIgnoreCase(code))
                .count();
        TwinScales fixed = result.improved() ? result.scales() : TwinScales.neutral();
        DigitalTwinCalibrator.CurveFit fit =
                newCalibrator(new DigitalTwinCalibrator.Config()).fitInsulinCurve(train, val, fixed, code, doseCount);

        che.glucosemonitorbe.entity.UserInsulinCurve row = insulinCurveRepository
                .findByUserIdAndInsulinCode(userId, code)
                .orElseGet(() -> che.glucosemonitorbe.entity.UserInsulinCurve.builder()
                        .userId(userId).insulinCode(code).build());
        row.setDiaHours(round(fit.scale().diaHours(catalog.diaHours())));
        row.setPeakMinutes(round(fit.scale().peakMinutes(catalog.peakMinutes(), catalog.diaHours())));
        row.setApplied(fit.applied());
        row.setMaeWithout(nanToNull(fit.maeWithout()));
        row.setMaeWith(nanToNull(fit.maeWith()));
        row.setDoseCount(fit.doseCount());
        row.setStatus(fit.status());
        row.setFittedAt(now);
        log.info("Insulin-curve calibration user={} insulin={} -> {} (peak {} min, duration {} h)",
                userId, code, fit.status(), row.getPeakMinutes(), row.getDiaHours());
        return row;
    }

    /**
     * The clock to replay this user on: their IANA zone if known (DST-aware, and a 30-day window
     * spans a transition twice a year), else the raw offset they last reported, else UTC - which
     * reproduces the behaviour from before the offset was persisted.
     */
    public java.time.ZoneId resolveUserZone(UserSettingsDTO settings, UUID userId) {
        if (settings == null) return ZoneOffset.UTC;
        String tz = settings.getTimezone();
        Integer offsetMinutes = settings.getUtcOffsetMinutes();
        // Diagnostics only - the resolution rule itself lives in UserZones.
        if (tz != null && !tz.isBlank() && UserZones.parseIana(tz) == null) {
            log.warn("User {}: unparseable timezone '{}' - falling back to the stored offset", userId, tz);
        } else if ((tz == null || tz.isBlank()) && offsetMinutes == null) {
            log.debug("User {}: no timezone recorded - replaying on UTC", userId);
        }
        return UserZones.resolve(tz, offsetMinutes);
    }

    /** Current twin status for a user (for the API / UI). */
    @Transactional(readOnly = true)
    public che.glucosemonitorbe.dto.DigitalTwinStatusDTO getStatus(UUID userId) {
        return twinRepository.findByUserId(userId)
                .map(t -> che.glucosemonitorbe.dto.DigitalTwinStatusDTO.builder()
                        .applied(Boolean.TRUE.equals(t.getApplied()))
                        .isfScale(t.getIsfScale())
                        .agScale(t.getAgScale())
                        .maeBaseline(t.getMaeBaseline())
                        .maeCalibrated(t.getMaeCalibrated())
                        .improvementPct(t.getImprovementPct())
                        .trainSamples(t.getTrainSamples())
                        .valSamples(t.getValSamples())
                        .confidence(t.getConfidence())
                        .status(t.getStatus())
                        .fittedAt(t.getFittedAt())
                        .neverCalibrated(false)
                        .build())
                .orElseGet(() -> che.glucosemonitorbe.dto.DigitalTwinStatusDTO.builder()
                        .applied(false)
                        .isfScale(1.0).agScale(1.0)
                        .neverCalibrated(true)
                        .status("not yet calibrated")
                        .build());
    }

    // -- Persistence ----------------------------------------------------------

    /** @param activityFit the activity stage's outcome, or {@code null} when it did not run (stored as neutral) */
    void persist(UUID userId, DigitalTwinCalibrator.Result r,
                 DigitalTwinCalibrator.ActivityFit activityFit, LocalDateTime now) {
        UserDigitalTwin twin = twinRepository.findByUserId(userId)
                .orElseGet(() -> UserDigitalTwin.builder().userId(userId).build());

        twin.setIsfScale(r.scales().isfScale());
        twin.setAgScale(r.scales().agScale());
        twin.setTMaxGScale(r.scales().tMaxGScale());
        twin.setEgpScale(r.scales().egpScale());
        twin.setResidualGrid(r.residual().toCsv());
        twin.setUncertaintySdGrid(r.uncertainty().toCsv());
        twin.setApplied(r.improved());
        twin.setMaeBaseline(nanToNull(r.maeBaseline()));
        twin.setMaeCalibrated(nanToNull(r.maeCalibrated()));
        twin.setImprovementPct(round(r.improvementFraction() * 100.0));
        twin.setTrainSamples(r.trainSamples());
        twin.setValSamples(r.valSamples());
        twin.setConfidence(r.confidence());
        twin.setStatus(r.status());
        che.glucosemonitorbe.hovorka.ActivityGains gains = activityFit != null && activityFit.applied()
                ? activityFit.gains() : che.glucosemonitorbe.hovorka.ActivityGains.NEUTRAL;
        twin.setActivityGainScale(gains.gainScale());
        twin.setActivityTailHalfLifeMin(gains.tailHalfLifeMin());
        twin.setActivityApplied(activityFit != null && activityFit.applied());
        twin.setActivitySamples(activityFit != null ? activityFit.activityCount() : 0);
        twin.setAbsorptionModel(
                che.glucosemonitorbe.hovorka.AbsorptionModel.of(featureToggleConfig.isGammaAbsorptionEnabled()).name());
        twin.setFittedAt(now);

        twinRepository.save(twin);
    }

    /**
     * The spans of the user's OPEN/CONFIRMED glycemic events: what their log can't explain. Dawn
     * windows are left out: they are systematic, repeatable patterns that the residual-bias model
     * should learn, not ignore.
     */
    private List<PredictionReplayEngine.TimeRange> flaggedWindows(UUID userId, java.time.ZoneId userZone) {
        if (!featureToggleConfig.isGlycemicEventDetectionEnabled()) return List.of();
        // Flag windows are stored in the user's local wall clock (GlycemicEventScanService runs on
        // that clock), so convert with the same zone rather than assuming UTC.
        return glycemicEventRepository
                .findByUserIdAndStateIn(userId, List.of(GlycemicEvent.State.OPEN, GlycemicEvent.State.CONFIRMED))
                .stream()
                .filter(f -> f.getCategory() != GlycemicEvent.Category.DAWN_PHENOMENON)
                .map(f -> new PredictionReplayEngine.TimeRange(
                        PredictionReplayEngine.toEpochMs(f.getWindowStart(), userZone),
                        PredictionReplayEngine.toEpochMs(f.getWindowEnd(), userZone)))
                .toList();
    }

    /**
     * Remove CGM readings inside a flagged window, so calibration doesn't learn from it. Falls back to
     * the full set when the exclusion would drop below {@link #MIN_CGM_READINGS} (fitting on that data
     * beats not fitting at all); such windows still carry no reliable event.
     */
    private List<PredictionReplayEngine.Reading> excludeFlaggedWindows(
            UUID userId, List<PredictionReplayEngine.Reading> cgm, List<PredictionReplayEngine.TimeRange> flagged) {
        if (flagged.isEmpty()) return cgm;
        List<PredictionReplayEngine.Reading> kept = cgm.stream()
                .filter(r -> flagged.stream().noneMatch(f -> r.epochMs() >= f.fromMs() && r.epochMs() <= f.toMs()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        if (kept.size() == cgm.size()) return cgm;
        if (kept.size() < MIN_CGM_READINGS) {
            log.debug("User {}: excluding {} flagged window(s) would drop below {} readings - "
                    + "calibrating without exclusion", userId, flagged.size(), MIN_CGM_READINGS);
            return cgm;
        }
        log.info("User {}: excluded {} CGM reading(s) in {} flagged glycemic-event window(s) from calibration",
                userId, cgm.size() - kept.size(), flagged.size());
        return kept;
    }

    // -- Helpers --------------------------------------------------------------

    /**
     * Flatten a {@link Note} into the replay engine's {@code Event}.
     *
     * <p>{@code isHypoTreatment()} must be carried through: the replay engine never sees the Note,
     * so this is the only chance to tell it a rescue carb absorbs on the rescue curve. Dropped, the
     * fit models a 15 g dextrose tablet over 240 minutes, meets a sharp real glucose rise it cannot
     * explain, and pays for the mismatch with {@code agScale}/{@code isfScale} - which then bias
     * <em>every</em> prediction for that user. That is precisely the titration corruption a rescue
     * carb is supposed to be immune to.
     *
     * <p>Package-private and static so that survival is directly testable, matching {@link #macro}.
     */
    public static PredictionReplayEngine.Event toEvent(Note n, java.time.ZoneId userZone) {
        String profile = n.getNutritionProfile();
        double carbs   = n.getCarbs()   != null ? n.getCarbs()   : 0.0;
        double insulin = n.getInsulin() != null ? n.getInsulin() : 0.0;
        PredictionReplayEngine.Event event = new PredictionReplayEngine.Event(
                PredictionReplayEngine.toEpochMs(n.getTimestamp(), userZone),
                carbs, insulin, n.isLongActing(),
                macro(profile, "protein"), macro(profile, "fat"), macro(profile, "fiber"),
                n.isHypoTreatment(), macro(profile, "estimatedGi"));
        // The label is the user's own statement that this dose was a correction; the engine still
        // checks the reading at dose time before trusting it for the ISF fit.
        event = event.withInsulinCode(n.getInsulinCode());
        if (n.isActivity()) event = event.asActivity(n.getDurationMin() == null ? 0 : n.getDurationMin());
        return n.isCorrectionBolus() ? event.asCorrection() : event;
    }

    /** Extract a numeric field (protein/fat/fiber/estimatedGi) from a nutrition_profile JSON blob; 0 if absent. */
    static double macro(String json, String key) {
        if (json == null || json.isEmpty()) return 0.0;
        Matcher m = Pattern.compile(String.format(MACRO_FMT, key)).matcher(json);
        return m.find() ? Math.max(0.0, Double.parseDouble(m.group(1))) : 0.0;
    }

    private static Double nanToNull(double v) {
        return Double.isNaN(v) ? null : round(v);
    }

    private static Double round(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return null;
        return Math.round(v * 1000.0) / 1000.0;
    }
}
