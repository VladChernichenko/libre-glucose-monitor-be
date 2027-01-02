package che.glucosemonitorbe.service;

import che.glucosemonitorbe.assistant.advice.CarbAdviceService;
import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.coefficients.ReplayInput;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.config.ForecastReliabilityProperties;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.empirical.EmpiricalEvent;
import che.glucosemonitorbe.empirical.EmpiricalEventMapper;
import che.glucosemonitorbe.empirical.EmpiricalForecastCone;
import che.glucosemonitorbe.empirical.EmpiricalTwinEngine;
import che.glucosemonitorbe.empirical.EmpiricalTwinParams;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.forecast.ForecastReliability;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.CgmDeviationModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.ProteinGluconeogenesis;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.sick.SickModeService;
import che.glucosemonitorbe.sick.SickModeStatusDTO;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.watch.WatchStripService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class GlucoseCalculationsService {
    
    private final CarbsOnBoardService cobService;
    private final InsulinCalculatorService insulinCalculatorService;
    private final NoteRepository noteRepository;
    private final UserService userService;
    private final UserInsulinPreferencesService userInsulinPreferencesService;
    private final ObjectMapper objectMapper;
    private final FeatureToggleConfig featureToggleConfig;

    // Default constants for glucose calculations
    /**
     * Glucose rise (mmol/L) from {@code grams} absorbed: {@code grams * CSF / 10}, where the carb
     * coefficient CSF is the rise per 10 g with no insulin. It does not depend on ISF. A missing or
     * out-of-range CSF (outside 0.2-10) contributes nothing.
     */
    static double carbRiseMmol(double grams, Double csf) {
        if (csf == null || !Double.isFinite(csf) || csf < 0.2 || csf > 10.0 || !Double.isFinite(grams)) {
            return 0.0;
        }
        return grams * csf / 10.0;
    }
    private static final double DEFAULT_ISF = 1.0; // mmol/L per unit insulin
    private static final double DEFAULT_GLUCOSE_TREND = 0.0; // mmol/L per minute (stable)
    private static final double PREDICTION_HORIZON_MINUTES = 120.0; // 2 hours
    private static final double TREND_RISING_THRESHOLD = 0.3;
    private static final double TREND_FALLING_THRESHOLD = -0.3;
    private static final double PRE_BOLUS_TARGET_MINUTES = 15.0;
    private static final double PRE_BOLUS_MATCH_WINDOW_MINUTES = 90.0;
    private static final double PRE_BOLUS_MAX_TIMING_EFFECT = 1.2;
    private static final int PREDICTION_PATH_MINUTES = 240;       // default 4 h
    private static final int PREDICTION_PATH_MAX_MINUTES = 480;   // ceiling 8 h (HFHP / Dual Wave)
    // BE-P0-1 fix: 5-min dense step reduces per-request COB+IOB iterations from ~240 to ~48 (-80%).
    private static final int PREDICTION_PATH_STEP_MINUTES = 5;
    // Sparse step applies beyond 4 h (HFHP / Dual Wave tail) - 10 min is fine for that region.
    private static final int PREDICTION_PATH_STEP_SPARSE_MINUTES = 10;
    /** Likely-range cone drawn around the empirical forecast (90% of past errors per horizon). */
    private static final EmpiricalForecastCone EMPIRICAL_CONE = EmpiricalForecastCone.defaults();

    /** {@code absorptionMode} stamped on points forecast by the empirical twin. */
    private static final String EMPIRICAL_ABSORPTION_MODE = "EMPIRICAL_TWIN";

    /**
     * How far back activity notes are read for the forecast [h]: the late post-exercise window ends
     * 11 h after a session, plus room for a long session, so a 4 h ride that ended 11 h ago is
     * still complete. Model inputs only; the headline COB and IOB keep the 8 h window.
     */
    private static final int ACTIVITY_LOOKBACK_HOURS = 16;

    /**
     * How long after a past forecast's moment a note's {@code created_at} may lie and the note still
     * count as known then. A snapshot's moment is taken when the save is requested and Hibernate
     * stamps {@code created_at} at the insert after it, so the very note it was made for is "later".
     */
    public static final Duration REPLAY_CREATED_AT_SLACK = Duration.ofMinutes(1);
    private final UserSettingsService userSettingsService;
    private final NoteToCarbsEntryMapper noteToCarbsEntryMapper;

    /**
     * Optional: injected only when Hovorka model is on the classpath and enabled.
     * Using field injection to keep @RequiredArgsConstructor clean.
     */
    @Autowired(required = false)
    private HovorkaGlucosePredictionService hovorkaService;

    /** Optional, field-injected like {@link #hovorkaService}: keeps the constructor unchanged. */
    @Autowired(required = false)
    private che.glucosemonitorbe.service.food.FoodResponseService foodResponseService;

    /** Lazy: CarbAdviceService re-runs {@link #calculateGlucoseData} for its gram search. */
    @Lazy
    @Autowired(required = false)
    private CarbAdviceService carbAdviceService;

    /** Lazy: the watch strip reads the carb advice and the forecast this call just produced. */
    @Lazy
    @Autowired(required = false)
    private WatchStripService watchStripService;

    /** Lazy and optional: sick-mode status and the stubborn-high proposal for the dashboard. */
    @Lazy
    @Autowired(required = false)
    private SickModeService sickModeService;

    /** Optional: tells whether the user accepted new coefficients within the last 3 days. */
    @Autowired(required = false)
    private CoefficientsVerificationService coefficientsVerificationService;

    /** Optional: hides a forecast that isn't reliable (null = never hidden). */
    @Autowired(required = false)
    private ForecastReliabilityProperties forecastReliabilityProperties;

    /** Lazy and optional: how many of the user's forecasts were checked, for the learning gate. */
    @Lazy
    @Autowired(required = false)
    private che.glucosemonitorbe.assistant.snapshot.HitRateService hitRateService;

    /** Lazy and optional: how far ahead the user's forecasts have been right. */
    @Lazy
    @Autowired(required = false)
    private che.glucosemonitorbe.assistant.snapshot.HorizonAccuracyService horizonAccuracyService;

    /** Lazy and optional: the stored CGM trend, for requests that carry none (web, alerts, chat). */
    @Lazy
    @Autowired(required = false)
    private CgmFreshnessService cgmFreshnessService;

    /**
     * The dashboard call: {@link #calculateGlucoseData} plus the fast-carbs-in-advance advice
     * (§6.13) and the watch strip, evaluated on the forecast just computed. The CGM trend is resolved
     * once per request ({@link #withResolvedTrend}) and that one value goes to the forecast and to the
     * advice, so the advice's own re-runs start from the same plasma glucose as the forecast they are
     * compared with. Requests carrying prospective (what-if)
     * notes skip the advice, so a what-if never touches the advice hold and the rescue-dose
     * re-run cannot recurse. Internal callers (alerts, chat, snapshots) call
     * {@link #calculateGlucoseData} directly and do not evaluate advice, so only dashboard requests
     * count against the hold.
     *
     * <p>This is the client's call (phone dashboard, watch glance), so it is the only place that
     * records the device's zone in {@code user_settings} ({@link #rememberClientZone}). Internal
     * callers of {@link #calculateGlucoseData} (alert scans, chat, snapshots) never write it: a
     * scheduler's zone is the server's, not the user's.</p>
     */
    public GlucoseCalculationsResponse calculateDashboard(GlucoseCalculationsRequest request) {
        rememberClientZone(request);
        GlucoseCalculationsRequest resolved = withResolvedTrend(request);
        GlucoseCalculationsResponse response = calculateGlucoseData(resolved);
        // Before anything reads the forecast: advice and the watch strip must not look past it either.
        limitToReliableHorizon(request.getUserId(), response);
        boolean whatIf = request.getProspectiveNotes() != null && !request.getProspectiveNotes().isEmpty();
        if (whatIf) {
            return response;
        }
        UUID userUUID = null;
        if (carbAdviceService != null && response.getPredictionPath() != null) {
            try {
                userUUID = userService.getUserByUsername(request.getUserId()).getId();
                double trend = resolved.getCurrentTrendMmolPerMin() != null ? resolved.getCurrentTrendMmolPerMin() : 0.0;
                carbAdviceService.evaluate(userUUID, response.getCalculatedAt(), request.getCurrentGlucose(),
                        trend, response.getPredictionPath()).ifPresent(response::setCarbAdvice);
            } catch (RuntimeException e) {
                // The forecast itself is still valid; never fail the dashboard over the advice.
                log.warn("Carb advice unavailable for user={}: {}", request.getUserId(), e.getMessage(), e);
            }
        }
        if (watchStripService != null) {
            // After the carb advice: the strip reads it. Own try/catch so a failure leaves watch null.
            try {
                if (userUUID == null) {
                    userUUID = userService.getUserByUsername(request.getUserId()).getId();
                }
                watchStripService.evaluate(userUUID, response).ifPresent(response::setWatch);
            } catch (RuntimeException e) {
                log.warn("Watch strip unavailable for user={}: {}", request.getUserId(), e.getMessage(), e);
            }
        }
        if (sickModeService != null) {
            // Own try/catch so a failure leaves sickMode null.
            try {
                if (userUUID == null) {
                    userUUID = userService.getUserByUsername(request.getUserId()).getId();
                }
                SickModeStatusDTO sick = sickModeService.statusForDashboard(userUUID);
                if (sick.active()) {
                    response.setSickMode(sick);
                }
            } catch (RuntimeException e) {
                log.warn("Sick mode status unavailable for user={}: {}", request.getUserId(), e.getMessage(), e);
            }
        }
        if (coefficientsVerificationService != null) {
            // Own try/catch: a failure leaves the forecast intact with an inactive marker.
            CoefficientsVerificationDTO verification;
            try {
                if (userUUID == null) {
                    userUUID = userService.getUserByUsername(request.getUserId()).getId();
                }
                verification = coefficientsVerificationService.status(userUUID, LocalDateTime.now());
            } catch (RuntimeException e) {
                log.warn("Coefficients verification unavailable for user={}: {}", request.getUserId(), e.getMessage(), e);
                verification = CoefficientsVerificationDTO.inactive();
            }
            response.setCoefficientsVerification(verification);
        }
        if (userUUID != null && response.getCurrentGlucose() != null) {
            latestDashboard.put(userUUID, new DashboardForecast(response, Instant.now()));
        }
        return response;
    }

    /**
     * How far the live forecast can be trusted right now, for dosing.
     *
     * @param shown the dashboard would show it at all
     * @param upTo4h it has also been right as far as 4 h ahead, where a dose's landing is read
     */
    public record ForecastTrust(boolean shown, boolean upTo4h) {}

    /** Judged exactly as the dashboard judges it; anything that fails counts as not trusted. */
    public ForecastTrust forecastTrust(UUID userId, LocalDateTime now, double glucose) {
        try {
            String username = userService.getUserById(userId).getUsername();
            GlucoseCalculationsResponse response = calculateGlucoseData(withResolvedTrend(
                    GlucoseCalculationsRequest.builder()
                            .userId(username)
                            .currentGlucose(glucose)
                            // timestamp only: no timezone, so this read never rewrites the user's zone
                            .clientTimeInfo(ClientTimeInfo.builder().timestamp(now.toString()).build())
                            .build()));
            limitToReliableHorizon(username, response);
            ForecastReliability reliability = response.getForecastReliability();
            Integer horizon = response.getForecastHorizonMinutes();
            boolean shown = (reliability == null || reliability.shown()) && (horizon == null || horizon > 0);
            return new ForecastTrust(shown, shown && (horizon == null || horizon >= 240));
        } catch (RuntimeException e) {
            log.warn("Forecast trust unavailable for user={}: {}", userId, e.getMessage(), e);
            return new ForecastTrust(false, false);
        }
    }

    /**
     * Cuts the forecast at the horizon it has actually been right up to: the points after it, and the
     * 2 h / 4 h numbers it does not reach, are left out. Only for a forecast that is otherwise shown, and
     * only on the dashboard: snapshots keep the whole path, or the longer horizons could never be scored.
     */
    private void limitToReliableHorizon(String username, GlucoseCalculationsResponse response) {
        ForecastReliabilityProperties props = forecastReliabilityProperties;
        if (horizonAccuracyService == null || props == null || !props.isEnabled()
                || props.getHorizonMinHitRate() <= 0
                || response.getForecastReliability() == null || !response.getForecastReliability().shown()
                || response.getPredictionPath() == null || response.getCalculatedAt() == null) {
            return;
        }
        int minutes;
        try {
            minutes = horizonAccuracyService.reliableMinutes(userService.getUserByUsername(username).getId(),
                    Instant.now(), props.getHorizonMinHitRate(), props.getHorizonMinChecks());
        } catch (RuntimeException e) {
            log.warn("Forecast horizon unavailable for user={}: {}", username, e.getMessage(), e);
            minutes = 0;
        }
        LocalDateTime until = response.getCalculatedAt().plusMinutes(minutes);
        response.setForecastHorizonMinutes(minutes);
        response.setPredictionPath(minutes == 0 ? List.of() : response.getPredictionPath().stream()
                .filter(p -> p.getTimestamp() != null && !p.getTimestamp().isAfter(until))
                .toList());
        if (minutes < 120) response.setTwoHourPrediction(null);
        if (minutes < 240) response.setFourHourPrediction(null);
    }

    /** A dashboard forecast older than this is not reused by the CGM-cycle alerts. */
    static final Duration DASHBOARD_FORECAST_MAX_AGE = Duration.ofMinutes(10);

    /** Reused only when its starting glucose is within this of the reading being alerted on. */
    static final double DASHBOARD_FORECAST_READING_TOLERANCE_MMOL = 0.5;

    private record DashboardForecast(GlucoseCalculationsResponse response, Instant computedAt) {}

    /** Last non-what-if dashboard forecast per user. In-memory: single instance only. */
    private final Map<UUID, DashboardForecast> latestDashboard = new ConcurrentHashMap<>();

    /**
     * The forecast the user's dashboard last showed, so the CGM-cycle alerts judge the same curve
     * as the on-screen chart and watch strip instead of a second run with server-side inputs (the
     * phone sends its own trend and clock). Empty when none exists, it is older than
     * {@link #DASHBOARD_FORECAST_MAX_AGE}, or it started from a glucose more than
     * {@link #DASHBOARD_FORECAST_READING_TOLERANCE_MMOL} away from {@code reading}; callers then
     * compute their own. Callers must treat the response as read-only.
     */
    public Optional<GlucoseCalculationsResponse> latestDashboardForecast(UUID userId, double reading, Instant now) {
        DashboardForecast f = latestDashboard.get(userId);
        if (f == null || f.computedAt().plus(DASHBOARD_FORECAST_MAX_AGE).isBefore(now)) {
            return Optional.empty();
        }
        Double start = f.response().getCurrentGlucose();
        if (start == null || Math.abs(start - reading) > DASHBOARD_FORECAST_READING_TOLERANCE_MMOL) {
            return Optional.empty();
        }
        return Optional.of(f.response());
    }

    /**
     * Records the client's zone and UTC offset in {@code user_settings} when they differ from the
     * stored ones. The nightly digital-twin calibration is a batch job with no request context, and
     * without this it cannot tell that notes.timestamp holds local wall time while cgm_readings holds
     * true UTC epochs - which put every meal userOffset away from the glucose response it caused
     * (audit F26). Written only when it changes, so the 30 s dashboard poll stays read-only and does
     * not evict the settings cache. Called only for client requests ({@link #calculateDashboard}).
     */
    private void rememberClientZone(GlucoseCalculationsRequest request) {
        ClientTimeInfo clientTime = request.getClientTimeInfo();
        String  clientZone      = clientTime != null ? clientTime.getTimezone()       : null;
        Integer clientUtcOffset = clientTime != null ? clientTime.getTimezoneOffset() : null;
        if (clientZone == null && clientUtcOffset == null) {
            return;
        }
        UUID userUUID = userService.getUserByUsername(request.getUserId()).getId();
        UserSettingsDTO stored = userSettingsService.getUserSettings(userUUID);
        boolean zoneChanged   = clientZone != null && !clientZone.equals(stored.getTimezone());
        boolean offsetChanged = clientUtcOffset != null
                && !clientUtcOffset.equals(stored.getUtcOffsetMinutes());
        if (zoneChanged || offsetChanged) {
            userSettingsService.recordClientZone(userUUID, clientZone, clientUtcOffset);
        }
    }

    /**
     * Calculate comprehensive glucose calculations including COB, IOB, and predictions
     */
    public GlucoseCalculationsResponse calculateGlucoseData(GlucoseCalculationsRequest request) {
        // Use client time instead of server time
        LocalDateTime currentTime = request.getClientTimeInfo() != null ? 
            request.getClientTimeInfo().toLocalDateTime() : 
            LocalDateTime.now();
        String userId = request.getUserId();
        

        // Convert username to UUID using UserService
        UUID userUUID = userService.getUserByUsername(userId).getId();

        // Shared, single source of truth for COB/IOB inputs, built from PERSISTED notes only
        // (nutrition-aware, long-acting excluded).
        ActiveCobIobInputs inputs = activeCobIobInputs(userUUID, currentTime);
        UserSettingsDTO userSettings = inputs.settings();
        List<Note> recentNotes = inputs.notes();

        // The zone in user_settings is read here, never written: only the client's own dashboard call
        // records it (calculateDashboard -> rememberClientZone). Internal callers, scheduled scans
        // included, would otherwise overwrite the user's zone with the server's.

        // Prospective (un-persisted) what-if events are an OVERLAY: they shape the prediction
        // path/curve only, never the headline COB/IOB. So a hypothetical meal from the Nutrition
        // screen can't silently change the "active carbs/insulin" the user sees as fact.
        List<CarbsEntry> carbsEntries = new ArrayList<>(inputs.carbsEntries());
        List<InsulinDose> insulinEntries = new ArrayList<>(inputs.insulinEntries());
        if (request.getProspectiveNotes() != null) {
            for (ProspectiveNoteDTO pn : request.getProspectiveNotes()) {
                int minsAgo = pn.getMinutesAgo() != null ? pn.getMinutesAgo() : 0;
                LocalDateTime noteTime = currentTime.minusMinutes(minsAgo);
                if (pn.getCarbs() != null && pn.getCarbs() > 0) {
                    carbsEntries.add(buildProspectiveCarbsEntry(pn, noteTime, userUUID));
                }
                if (pn.getInsulin() != null && pn.getInsulin() > 0) {
                    insulinEntries.add(buildProspectiveInsulinDose(pn, noteTime, userUUID));
                }
            }
        }

        Double avgBolusToMealMinutes = calculateAverageBolusToMealMinutes(recentNotes);

        RapidInsulinIobParameters rapidIob = inputs.rapidIob();

        // Headline COB/IOB = PERSISTED notes only (prospective excluded - see above), so these
        // are the shared single-source values.
        double activeCOB = cobService.calculateTotalCarbsOnBoard(inputs.carbsEntries(), currentTime, userSettings);

        // Calculate active insulin on board (bolus IOB curve from user's rapid insulin catalog)
        double activeIOB = insulinCalculatorService.calculateTotalActiveInsulin(
                inputs.insulinEntries(), currentTime, rapidIob.diaHours(), rapidIob.peakMinutes());
        
        // Calculate 2-hour prediction
        double predictionHorizon = request.getPredictionHorizonMinutes() != null ? 
            request.getPredictionHorizonMinutes() : PREDICTION_HORIZON_MINUTES;
        LocalDateTime predictionTime = currentTime.plusMinutes((long) predictionHorizon);
        
        double futureCOB = cobService.calculateTotalCarbsOnBoard(carbsEntries, predictionTime, userSettings);
        double futureIOB = insulinCalculatorService.calculateTotalActiveInsulin(
                insulinEntries, predictionTime, rapidIob.diaHours(), rapidIob.peakMinutes());
        
        // Calculate prediction factors using user-specific settings
        PredictionFactors factors = calculatePredictionFactors(
            activeCOB, futureCOB, activeIOB, futureIOB, predictionHorizon, userSettings, avgBolusToMealMinutes, carbsEntries, currentTime);

        ForecastPaths paths = forecastPaths(request.getCurrentGlucose(), currentTime, carbsEntries, insulinEntries,
                inputs, userUUID, avgBolusToMealMinutes, request.getCurrentTrendMmolPerMin(),
                request.getPredictionPathMinutes(), !Boolean.FALSE.equals(request.getPersonalFoodFactors()), null);
        PredictionEngine engine = paths.engine();
        List<PredictionPointDTO> empiricalPath = paths.empirical();
        List<PredictionPointDTO> predictionPath = paths.primary();

        // Determine trend from the same predictionPath the chart renders, not a separate
        // carbContribution-based formula - see determineTrend's javadoc for why.
        String trend = determineTrend(predictionPath, request.getCurrentGlucose(),
                factors, predictionHorizon);

        // twoHourPrediction MUST come from the same predictionPath the chart renders, not a
        // separate COB/IOB-only formula - otherwise the headline and the chart can (and did)
        // disagree, including in direction (headline predicting a rise while the chart the
        // user is looking at is falling toward hypo range). Mirrors how fourHourPrediction
        // below is already read off predictionPath. Falls back to the analytical formula only
        // if the path is unexpectedly empty.
        int twoHourIndex = (int) Math.round(predictionHorizon / PREDICTION_PATH_STEP_MINUTES) - 1;
        double predictedGlucose;
        double uncertaintySd = 2.3;
        if (!predictionPath.isEmpty()) {
            int idx2h = Math.max(0, Math.min(twoHourIndex, predictionPath.size() - 1));
            PredictionPointDTO atTwoHours = predictionPath.get(idx2h);
            predictedGlucose = atTwoHours.getPredictedGlucose();
            if (atTwoHours.getUncertaintySd() != null && Double.isFinite(atTwoHours.getUncertaintySd())) {
                uncertaintySd = atTwoHours.getUncertaintySd();
            }
        } else {
            predictedGlucose = calculatePredictedGlucose(request.getCurrentGlucose(), factors, predictionHorizon);
        }
        double confidence = confidenceFromUncertainty(uncertaintySd);

        // fourHourPrediction = point at exactly 240 min (PREDICTION_PATH_MINUTES).
        // eightHourPrediction = last point when path extends beyond 4 h (HFHP / Dual Wave).
        // BE-P0-1: with step=5 min the 4 h path has 48 points (240/5); index 47.
        final int fourHourIndex = PREDICTION_PATH_MINUTES / PREDICTION_PATH_STEP_MINUTES - 1;
        Double fourHourPrediction = null;
        Double eightHourPrediction = null;
        if (!predictionPath.isEmpty()) {
            // Exact 4h mark - clamp to last available if path is shorter
            int idx4h = Math.min(fourHourIndex, predictionPath.size() - 1);
            fourHourPrediction = predictionPath.get(idx4h).getPredictedGlucose();
            // 8h mark only when path has more points than a plain 4h path (HFHP / Dual Wave extension).
            if (predictionPath.size() > PREDICTION_PATH_MINUTES / PREDICTION_PATH_STEP_MINUTES) {
                eightHourPrediction = predictionPath.get(predictionPath.size() - 1).getPredictedGlucose();
            }
        }

        boolean whatIf = request.getProspectiveNotes() != null && !request.getProspectiveNotes().isEmpty();
        ForecastReliability reliability = whatIf ? null : assessReliability(userUUID, request, currentTime,
                recentNotes, activeCOB, activeIOB, predictedGlucose, engine == PredictionEngine.BOTH
                        ? twoHourOf(empiricalPath, twoHourIndex) : null);

        return GlucoseCalculationsResponse.builder()
                .forecastReliability(reliability)
                .activeCarbsOnBoard(Math.round(activeCOB * 10.0) / 10.0)
                .activeCarbsUnit("g")
                .activeInsulinOnBoard(Math.round(activeIOB * 100.0) / 100.0)
                .activeInsulinUnit("units")
                .twoHourPrediction(Math.round(predictedGlucose * 10.0) / 10.0)
                .fourHourPrediction(fourHourPrediction)
                .eightHourPrediction(eightHourPrediction)
                .predictionTrend(trend)
                .predictionUnit("mmol/L")
                .currentGlucose(request.getCurrentGlucose())
                .currentGlucoseUnit("mmol/L")
                .calculatedAt(currentTime)
                .confidence(Math.round(confidence * 100.0) / 100.0)
                .factors(factors)
                .predictionPath(predictionPath)
                .empiricalPredictionPath(engine == PredictionEngine.BOTH ? empiricalPath : null)
                .lateProteinRise(ProteinGluconeogenesis.lateRise(
                        modelMealEntries(carbsEntries, recentNotes), currentTime, PREDICTION_PATH_MINUTES).orElse(null))
                // Say so when the forecast had to stand in someone else's dosing settings for the
                // user's own, rather than presenting it as if it were calibrated to them.
                .uncalibratedDosingInputs(uncalibratedDosingInputs(userSettings, currentTime))
                .build();
    }

    /** The forecast curves of one calculation: {@code empirical} is null under the Hovorka engine. */
    private record ForecastPaths(PredictionEngine engine, List<PredictionPointDTO> empirical,
                                 List<PredictionPointDTO> primary) {}

    /**
     * The curves {@link #calculateGlucoseData} and {@link #replayPath} share, by the engine in the
     * inputs' settings.
     *
     * @param replayAt null for a live forecast; for a past one its instant, and then nothing stored
     *                 later is read and the settings are only those in {@code inputs}
     */
    private ForecastPaths forecastPaths(double currentGlucose, LocalDateTime currentTime,
                                        List<CarbsEntry> carbsEntries, List<InsulinDose> insulinEntries,
                                        ActiveCobIobInputs inputs, UUID userUUID, Double avgBolusToMealMinutes,
                                        Double currentTrendMmolPerMin, Integer pathMinutes,
                                        boolean personalFoods, Instant replayAt) {
        UserSettingsDTO userSettings = inputs.settings();
        // A stored EMPIRICAL / BOTH falls back to Hovorka while the twin is switched off.
        PredictionEngine engine = userSettings.getPredictionEngine() != null
                && featureToggleConfig.isEmpiricalTwinEnabled()
                ? userSettings.getPredictionEngine() : PredictionEngine.HOVORKA;
        List<PredictionPointDTO> empiricalPath = engine == PredictionEngine.HOVORKA ? null
                : buildEmpiricalPath(currentGlucose, currentTime,
                        carbsEntries, insulinEntries, inputs.notes(), userSettings, inputs.rapidIob(),
                        userUUID, currentTrendMmolPerMin, replayAt);

        // EMPIRICAL replaces the path (so the headline predictions are read off it too);
        // BOTH keeps the Hovorka path primary and returns the empirical one beside it.
        List<PredictionPointDTO> primary = engine == PredictionEngine.EMPIRICAL
                ? empiricalPath
                : buildPredictionPath(currentGlucose, currentTime, carbsEntries, insulinEntries, userUUID,
                        userSettings, avgBolusToMealMinutes, inputs.rapidIob(), currentTrendMmolPerMin,
                        pathMinutes, personalFoods, replayAt);
        return new ForecastPaths(engine, empiricalPath, primary);
    }

    /**
     * Recomputes a past forecast with the given settings: the primary path of
     * {@link #calculateGlucoseData}, always {@value #PREDICTION_PATH_MINUTES} min long. It sees only
     * what was known at the time: notes timed and entered by then, CGM readings up to then, and the
     * illness as it stood then. What the app has learned since (digital twin, food factors, insulin
     * curve) is today's; with twin proposals on, the twin's ISF and carb scales are left out. The
     * stored settings are not read and nothing is written.
     */
    public List<PredictionPointDTO> replayPath(ReplayInput in) {
        SickProfile sick = in.settings().getSickProfile() == null ? SickProfile.EMPTY : in.settings().getSickProfile();
        ActiveCobIobInputs inputs = activeCobIobInputs(in.userId(), in.at(),
                in.settings().withSickProfile(sick.asOf(in.at())), in.instant());
        LocalDateTime end = in.at().plusMinutes(PREDICTION_PATH_MINUTES);
        return forecastPaths(in.startGlucose(), in.at(), inputs.carbsEntries(), inputs.insulinEntries(), inputs,
                in.userId(), calculateAverageBolusToMealMinutes(inputs.notes()), null, null, true, in.instant())
                .primary().stream()
                .filter(p -> !p.getTimestamp().isAfter(end))
                .toList();
    }

    /**
     * Whether this forecast is reliable enough to show ({@link ForecastReliability}). Null when the
     * check is off. Never fails the forecast: a lookup error leaves that input unknown, and an
     * unknown input never hides a forecast on its own.
     *
     * @param otherTwoHour the empirical engine's 2 h value when the user runs BOTH engines, else null
     */
    private ForecastReliability assessReliability(UUID userId, GlucoseCalculationsRequest request,
                                                  LocalDateTime now, List<Note> recentNotes,
                                                  double cob, double iob, double twoHour, Double otherTwoHour) {
        ForecastReliabilityProperties props = forecastReliabilityProperties;
        if (props == null || !props.isEnabled() || request.getCurrentGlucose() == null) {
            return null;
        }
        LocalDateTime inputsSince = now.minusMinutes(props.getInputLookbackMinutes());
        LocalDateTime reboundSince = now.minusMinutes(props.getReboundLookbackMinutes());
        boolean inputsLogged = false;
        boolean carbsSinceLow = false;
        for (Note n : recentNotes) {
            LocalDateTime t = n.getTimestamp();
            if (t == null || t.isAfter(now)) continue;
            boolean carbs = n.getCarbs() != null && n.getCarbs() > 0;
            boolean rapid = n.getInsulin() != null && n.getInsulin() > 0 && !n.isLongActing();
            if (!t.isBefore(inputsSince) && (carbs || rapid || n.isActivity())) inputsLogged = true;
            if (!t.isBefore(reboundSince) && carbs) carbsSinceLow = true;
        }
        Double recentLow = null;
        if (cgmFreshnessService != null) {
            try {
                java.util.OptionalDouble low = cgmFreshnessService.recentLowMmol(userId, Instant.now(),
                        Duration.ofMinutes(props.getReboundLookbackMinutes()));
                if (low.isPresent()) recentLow = low.getAsDouble();
            } catch (RuntimeException e) {
                log.warn("Recent CGM low unavailable for user={}: {}", userId, e.getMessage(), e);
            }
        }
        Integer goodMeals = null;
        if (hitRateService != null && props.getMinGoodMealsToForecast() > 0) {
            try {
                goodMeals = hitRateService.goodMeals(userId);
            } catch (RuntimeException e) {
                log.warn("Forecast good-meal count unavailable for user={}: {}", userId, e.getMessage(), e);
            }
        }
        ForecastReliability.Inputs in = new ForecastReliability.Inputs(request.getCurrentTrendMmolPerMin(),
                request.getCurrentGlucose(), recentLow, inputsLogged, carbsSinceLow, cob, iob, twoHour, otherTwoHour,
                goodMeals);
        ForecastReliability verdict = ForecastReliability.assess(in, props.thresholds());
        if (!verdict.shown()) {
            log.info("Forecast hidden for user={}: score={} reasons={} trend={} low={} logged={} goodMeals={}",
                    userId, verdict.score(), verdict.reasons(), request.getCurrentTrendMmolPerMin(), recentLow,
                    inputsLogged, goodMeals);
        }
        return verdict;
    }

    private static Double twoHourOf(List<PredictionPointDTO> path, int twoHourIndex) {
        if (path == null || path.isEmpty()) return null;
        return path.get(Math.max(0, Math.min(twoHourIndex, path.size() - 1))).getPredictedGlucose();
    }

    // ---
    // Shared COB/IOB inputs - single source of truth for the dashboard headline.
    // ---

    /** COB/IOB calculation inputs derived from a user's persisted notes. */
    public record ActiveCobIobInputs(
            List<Note> notes,
            List<CarbsEntry> carbsEntries,
            List<InsulinDose> insulinEntries,
            UserSettingsDTO settings,
            RapidInsulinIobParameters rapidIob) {}

    /**
     * Builds COB/IOB inputs from a user's PERSISTED notes over the standard 8-hour window,
     * using the same nutrition-aware carb converter and the same long-acting exclusion the
     * dashboard uses. {@link #calculateGlucoseData} delegates here.
     */
    public ActiveCobIobInputs activeCobIobInputs(UUID userId, LocalDateTime now) {
        return activeCobIobInputs(userId, now, userSettingsService.getUserSettings(userId), null);
    }

    private ActiveCobIobInputs activeCobIobInputs(UUID userId, LocalDateTime now, UserSettingsDTO settings,
                                                  Instant replayAt) {
        RapidInsulinIobParameters rapidIob = userInsulinPreferencesService.getRapidIobParameters(userId);
        List<Note> notes = getRecentNotes(userId, now, replayAt);
        java.util.function.Function<String, RapidInsulinIobParameters> curveByCode =
                userInsulinPreferencesService.rapidCurveByCode(userId);
        List<CarbsEntry> carbsEntries = new ArrayList<>(notes.stream()
                .filter(note -> note.getCarbs() != null && note.getCarbs() > 0)
                .map(this::convertNoteToCarbsEntry)
                .toList());
        List<InsulinDose> insulinEntries = new ArrayList<>(notes.stream()
                // Long-acting (basal) doses are not rapid-acting boluses - exclude from bolus IOB.
                .filter(note -> note.getInsulin() != null && note.getInsulin() > 0 && !note.isLongActing())
                .map(note -> convertNoteToInsulinDose(note, curveByCode))
                .toList());
        return new ActiveCobIobInputs(notes, carbsEntries, insulinEntries, settings, rapidIob);
    }

    /**
     * Resolves the ISF effective at a specific point in time (per-meal-window manual
     * override if set, otherwise the autotuned isf), falling back to DEFAULT_ISF if
     * neither is set.
     */
    private double resolveIsf(UserSettingsDTO userSettings, LocalDateTime time) {
        Double effectiveIsf = userSettings.getEffectiveIsf(time);
        return effectiveIsf != null ? effectiveIsf : DEFAULT_ISF;
    }

    /**
     * Forecast by the empirical twin from the same carb and insulin entries the Hovorka path is
     * given (prospective overlays included), plus logged activity. Emits the same grid as the
     * 4 h Hovorka path: one point every 5 min from +5 to +240.
     *
     * <p>The twin also carries the part of the measured CGM trend its logged events do not explain,
     * measured from the same observed trend the Hovorka path uses, so a fall with nothing logged no
     * longer reads flat. Switched off by {@code app.features.empirical-trend-carry-enabled=false},
     * which leaves the v2.4 behaviour: a forecast from the single CGM value at the anchor.</p>
     */
    private List<PredictionPointDTO> buildEmpiricalPath(
            double currentGlucose,
            LocalDateTime currentTime,
            List<CarbsEntry> carbsEntries,
            List<InsulinDose> insulinEntries,
            List<Note> recentNotes,
            UserSettingsDTO userSettings,
            RapidInsulinIobParameters rapidIob,
            UUID userUUID,
            Double currentTrendMmolPerMin,
            Instant replayAt
    ) {
        // The user's own ISF (for the meal window "now" falls in), carb ratio and insulin profile.
        EmpiricalTwinParams params = EmpiricalTwinParams.forUser(
                userSettings.getEffectiveIsf(currentTime), userSettings.getEffectiveGramsPerUnit(currentTime),
                userSettings.getEffectiveGramsPerUnitByWindow(currentTime),
                rapidIob.diaHours(), rapidIob.peakMinutes());
        if (featureToggleConfig.isEmpiricalTrendCarryEnabled()) {
            params = params.withTrendDecayMin(EmpiricalTwinParams.LIVE_TREND_DECAY_MIN);
        }
        boolean latePhase = featureToggleConfig.isActivityLoggingEnabled()
                && featureToggleConfig.isExerciseLatePhaseEnabled();
        if (latePhase) {
            params = params.withWalkLateDrop(EmpiricalTwinParams.LIVE_WALK_LATE_DROP);
        }
        if (featureToggleConfig.isActivityLoggingEnabled()
                && featureToggleConfig.isWalkInsulinBoostEnabled()) {
            params = params.withWalkBoost(EmpiricalTwinParams.LIVE_WALK_BOOST);
        }
        if (featureToggleConfig.isFatMagnitudeEnabled()) {
            params = params.withFatCarbEquiv(EmpiricalTwinParams.LIVE_FAT_CARB_EQUIV);
        }
        if (featureToggleConfig.isAlcoholMorningWindowEnabled()) {
            params = params.withAlcoholWindow(EmpiricalTwinParams.LIVE_ALC_DELAY_H,
                    EmpiricalTwinParams.LIVE_ALC_SPREAD_H);
        }
        if (featureToggleConfig.isAlcoholHalvedEnabled()) {
            params = params.withAlcoholScale(EmpiricalTwinParams.LIVE_ALC_SCALE);
        }
        List<EmpiricalEvent> events = new ArrayList<>();
        carbsEntries.forEach(c -> events.add(EmpiricalEventMapper.carbs(c)));
        insulinEntries.forEach(d -> events.add(EmpiricalEventMapper.insulin(d)));
        if (featureToggleConfig.isActivityLoggingEnabled()) {
            // With the late phase on, activity is read over ACTIVITY_LOOKBACK_HOURS rather than the
            // 8 h of recentNotes: a session that ended 9 h ago is in its late window right now.
            List<Note> activityNotes = latePhase ? getActivityNotes(userUUID, currentTime, replayAt) : recentNotes;
            activityNotes.forEach(n -> EmpiricalEventMapper.walk(n).ifPresent(events::add));
        }
        if (featureToggleConfig.isAlcoholFromNotesEnabled()) {
            // Alcohol's window opens 11 h after the drink, so these come from the same long lookback.
            getModelNotes(userUUID, currentTime, replayAt)
                    .forEach(n -> EmpiricalEventMapper.alcohol(n).ifPresent(events::add));
        }

        long anchor = EmpiricalEventMapper.epochMs(currentTime);
        List<PredictionReplayEngine.Reading> cgm =
                List.of(new PredictionReplayEngine.Reading(anchor, currentGlucose));
        // The same observed trend the Hovorka path measures its deviation from: the phone's own
        // trend when it sent one, else the stored readings. deviationTrend takes the lower of the
        // 15-min trend and the recent slope, i.e. the more hypo-cautious of the two rates, so a
        // rise that has already levelled off is not carried at its earlier rate - but a fall that
        // has levelled off still is. That errs toward forecasting low, which is the safer error
        // here; worth re-checking once this engine has replayed forecasts of its own to fit on.
        // NaN (unknown) carries nothing.
        double anchorTrend = currentTrendMmolPerMin != null ? currentTrendMmolPerMin : storedTrend(userUUID, replayAt);
        double observedTrend = CgmDeviationModel.deviationTrend(
                anchorTrend, storedRecentTrend(userUUID, anchorTrend, replayAt));
        List<PredictionPointDTO> points = new ArrayList<>();
        // Full horizon look-ahead: prospective entries ahead of now count, as in the Hovorka path.
        for (EmpiricalTwinEngine.Point p : EmpiricalTwinEngine.forecast(anchor, cgm, events,
                params, EmpiricalTwinEngine.HORIZON_MIN, observedTrend)) {
            if (p.minute() == 0) continue;
            // Likely-range cone: a point at the anchor, widening with the horizon.
            double half = EMPIRICAL_CONE.halfWidthMmol(p.minute());
            points.add(PredictionPointDTO.builder()
                    .timestamp(currentTime.plusMinutes(p.minute()))
                    .predictedGlucose(Math.round(p.mmol() * 10.0) / 10.0)
                    .predictedGlucoseLower(Math.round(Math.max(0.0, p.mmol() - half) * 10.0) / 10.0)
                    .predictedGlucoseUpper(Math.round((p.mmol() + half) * 10.0) / 10.0)
                    .uncertaintySd(Math.round(half / EmpiricalForecastCone.Z * 100.0) / 100.0)
                    .confidenceLevel(EmpiricalForecastCone.COVERAGE)
                    .absorptionMode(EMPIRICAL_ABSORPTION_MODE)
                    .build());
        }
        return points;
    }

    /** Whether the forecast is the Hovorka model's: switched on, and the service present. */
    private boolean hovorkaActive() {
        return featureToggleConfig.isHovorkaModelEnabled() && hovorkaService != null;
    }

    /**
     * The request with the CGM trend its Hovorka forecast will start from, so the forecast and the
     * carb advice computed from it share one value. The request itself when it already carries a
     * trend, or when the Hovorka model is off (the OpenAPS path reads a missing trend as no momentum).
     */
    private GlucoseCalculationsRequest withResolvedTrend(GlucoseCalculationsRequest request) {
        if (request.getCurrentTrendMmolPerMin() != null || cgmFreshnessService == null || !hovorkaActive()) {
            return request;
        }
        UUID userId = userService.getUserByUsername(request.getUserId()).getId();
        double trend = storedTrend(userId, null);
        // Unknown stays unset: a 0 would read as "glucose is flat" to the CGM deviation term.
        return Double.isFinite(trend) ? request.toBuilder().currentTrendMmolPerMin(trend).build() : request;
    }

    /**
     * The CGM trend [mmol/L per minute] from stored readings, for a request that carries none.
     * NaN (unknown) when no source is wired, there is no fresh pair of readings, or the lookup
     * fails: the forecast then neither compensates the sensor lag nor carries a CGM deviation.
     * With {@code replayAt}, the trend as it was at that past instant; a failed
     * lookup then propagates, or one of two compared runs could go on without it.
     */
    private double storedTrend(UUID userId, Instant replayAt) {
        if (cgmFreshnessService == null) {
            return Double.NaN;
        }
        try {
            return (replayAt != null ? cgmFreshnessService.trendAt(userId, replayAt)
                    : cgmFreshnessService.freshTrendMmolPerMin(userId, Instant.now())).orElse(Double.NaN);
        } catch (RuntimeException e) {
            if (replayAt != null) throw e;
            // The forecast is still valid without the lag correction; never fail it over the trend.
            log.warn("Stored CGM trend unavailable for user={}: {}", userId, e.getMessage(), e);
            return Double.NaN;
        }
    }

    /**
     * The slope of the user's last few stored CGM readings [mmol/L per minute], which caps the CGM
     * deviation the forecast carries ({@code CgmDeviationModel.deviationTrend}). NaN (unknown, no
     * cap) when the trend itself is unknown, the deviation or its cap is off, no source is wired,
     * there is no fresh pair of readings 3 to 7 minutes apart, or the lookup fails.
     * With {@code replayAt}, the slope as it was at that past instant; a failed
     * lookup then propagates, or one of two compared runs could go on without it.
     */
    private double storedRecentTrend(UUID userId, double trend, Instant replayAt) {
        if (cgmFreshnessService == null || !Double.isFinite(trend)
                || CgmDeviationModel.decayMinutes <= 0 || !CgmDeviationModel.recentSlopeCap) {
            return Double.NaN;
        }
        try {
            return (replayAt != null ? cgmFreshnessService.recentTrendAt(userId, replayAt)
                    : cgmFreshnessService.freshRecentTrendMmolPerMin(userId, Instant.now())).orElse(Double.NaN);
        } catch (RuntimeException e) {
            if (replayAt != null) throw e;
            // The forecast is still valid with the 15-minute trend alone; never fail it over the cap.
            log.warn("Recent CGM slope unavailable for user={}: {}", userId, e.getMessage(), e);
            return Double.NaN;
        }
    }

    private List<PredictionPointDTO> buildPredictionPath(
            double currentGlucose,
            LocalDateTime currentTime,
            List<CarbsEntry> carbsEntries,
            List<InsulinDose> insulinEntries,
            UUID userUUID,
            UserSettingsDTO userSettings,
            Double avgBolusToMealMinutes,
            RapidInsulinIobParameters rapidIob,
            Double currentTrendMmolPerMin,
            Integer pathMinutesOverride,
            boolean personalFoods,
            Instant replayAt
    ) {
        // -- Hovorka 2-compartment ODE model (feature-flagged) -----------------
        if (hovorkaActive()) {
            // Long-acting notes from the last BasalInsulinResolver.LOOKBACK_HOURS (56 h), so an
            // overdue degludec dose is still included
            List<Note> longActingNotes = getLongActingNotes(userUUID, currentTime, replayAt);
            List<Note> recentNotes = getRecentNotes(userUUID, currentTime, replayAt);
            int pathMinutes = resolvePathDurationMinutes(carbsEntries, pathMinutesOverride);
            log.debug("Using Hovorka ODE model for user={} pathMinutes={}", userUUID, pathMinutes);
            // Account for logged activity (inert when the feature is off or no activity is logged).
            // With the late phase on, activity is read over ACTIVITY_LOOKBACK_HOURS rather than the
            // 8 h of recentNotes: a session that ended 9 h ago is in its late window right now.
            che.glucosemonitorbe.hovorka.ActivityProvider activity =
                    featureToggleConfig.isActivityLoggingEnabled()
                            ? (featureToggleConfig.isExerciseLatePhaseEnabled()
                                    ? che.glucosemonitorbe.hovorka.NotesActivityProvider
                                            .fromNotesWithLatePhase(getActivityNotes(userUUID, currentTime, replayAt))
                                    : che.glucosemonitorbe.hovorka.NotesActivityProvider.fromNotes(recentNotes))
                            : che.glucosemonitorbe.hovorka.ActivityProvider.NONE;
            // Learned per-food factors (switch C): set before the predictor sees the entries.
            List<CarbsEntry> modelEntries = modelMealEntries(carbsEntries, recentNotes);
            if (personalFoods && foodResponseService != null) {
                foodResponseService.applyTo(userUUID, modelEntries);
            }
            double trend = currentTrendMmolPerMin != null ? currentTrendMmolPerMin : storedTrend(userUUID, replayAt);
            double recentTrend = storedRecentTrend(userUUID, trend, replayAt);
            if (replayAt != null) {
                return hovorkaService.buildPredictionPath(
                        currentGlucose, trend, recentTrend,
                        currentTime,
                        modelEntries, insulinEntries,
                        longActingNotes, userUUID, pathMinutes, activity, userSettings);
            }
            return hovorkaService.buildPredictionPath(
                    currentGlucose, trend, recentTrend,
                    currentTime,
                    modelEntries, insulinEntries,
                    longActingNotes, userUUID, pathMinutes, activity);
        }

        // -- OpenAPS exponential model (default) -------------------------------
        double preBolusTimingContribution = calculatePreBolusTimingContribution(avgBolusToMealMinutes);
        double activeCobNow = cobService.calculateTotalCarbsOnBoard(carbsEntries, currentTime, userSettings);
        double activeIobNow = insulinCalculatorService.calculateTotalActiveInsulin(
                insulinEntries, currentTime, rapidIob.diaHours(), rapidIob.peakMinutes());

        // Velocity for the momentum-blend term: clamp to sane physiological range.
        double velocity = currentTrendMmolPerMin != null
                ? Math.max(-0.15, Math.min(0.15, currentTrendMmolPerMin))
                : 0.0;

        int pathMinutes = resolvePathDurationMinutes(carbsEntries, pathMinutesOverride);

        List<PredictionPointDTO> points = new ArrayList<>();
        final double diaHours = rapidIob.diaHours();
        final double peakMinutes = rapidIob.peakMinutes();
        final String pathAbsorptionMode = resolvePathAbsorptionMode(carbsEntries);

        // Per-step IOB/ISF accumulation: ISF can vary by meal window across the path,
        // so each step's incremental IOB change is priced at the ISF effective for
        // that step, rather than applying one ISF snapshot to the whole cumulative delta.
        double previousIob = activeIobNow;
        double cumulativeInsulinEffect = 0.0;

        for (int minute = PREDICTION_PATH_STEP_MINUTES; minute <= pathMinutes; ) {
            LocalDateTime t = currentTime.plusMinutes(minute);
            double cobAtT = cobService.calculateTotalCarbsOnBoard(carbsEntries, t, userSettings);
            double iobAtT = insulinCalculatorService.calculateTotalActiveInsulin(
                    insulinEntries, t, diaHours, peakMinutes);

            double stepIsf = resolveIsf(userSettings, t);
            double carbsDeliveredEffect = carbRiseMmol(
                    activeCobNow - cobAtT, userSettings.getWindowCsf(t));
            cumulativeInsulinEffect += -((previousIob - iobAtT) * stepIsf);
            previousIob = iobAtT;
            double insulinDeliveredEffect = cumulativeInsulinEffect;
            double timingProgress = Math.min(1.0, minute / PREDICTION_HORIZON_MINUTES);
            double timingEffect = preBolusTimingContribution * timingProgress;

            double modelEffect = carbsDeliveredEffect + insulinDeliveredEffect + timingEffect;

            // Momentum-blend: for short horizons anchor to current sensor velocity; for
            // long horizons let the COB/IOB model dominate.  Half-weight at ~30 min.
            double blend = Math.exp(-minute / 30.0);
            double momentumEffect = velocity * minute;
            double totalEffect = blend * momentumEffect + (1.0 - blend) * modelEffect;

            double predicted = currentGlucose + totalEffect;
            predicted = Math.max(1.0, Math.min(25.0, predicted));
            points.add(PredictionPointDTO.builder()
                    .timestamp(t)
                    .predictedGlucose(Math.round(predicted * 10.0) / 10.0)
                    .carbAbsorptionEffect(Math.round(carbsDeliveredEffect * 100.0) / 100.0)
                    .insulinActivityEffect(Math.round(insulinDeliveredEffect * 100.0) / 100.0)
                    .absorptionMode(pathAbsorptionMode)
                    .build());

            int step = minute <= PREDICTION_PATH_MINUTES
                    ? PREDICTION_PATH_STEP_MINUTES
                    : PREDICTION_PATH_STEP_SPARSE_MINUTES;
            minute += step;
        }
        return points;
    }
    
    /**
     * Calculate prediction factors that contribute to glucose prediction
     */
    private PredictionFactors calculatePredictionFactors(
            double currentCOB, double futureCOB,
            double currentIOB, double futureIOB,
            double horizonMinutes, UserSettingsDTO userSettings, Double avgBolusToMealMinutes,
            List<CarbsEntry> carbsEntries, LocalDateTime currentTime) {
        // Use user-specific settings instead of defaults.
        // insulinContribution represents the IOB consumed by predictionTime, so resolve
        // ISF for that point in time (its meal window), not the request-time window.
        LocalDateTime predictionTime = currentTime.plusMinutes((long) horizonMinutes);
        double userISF = resolveIsf(userSettings, predictionTime);

        // Use delivered effect over horizon (delta now -> horizon), same model as prediction path.
        // This prevents overestimating both carb rise and insulin drop when part of effect is outside horizon.
        double carbContribution = carbRiseMmol(
                currentCOB - futureCOB, userSettings.getWindowCsf(predictionTime));
        double insulinContribution = -((currentIOB - futureIOB) * userISF);
        
        // Baseline contribution: assume minimal baseline drift
        double baselineContribution = 0.0;
        
        // Trend contribution: extrapolate current trend over prediction horizon
        double trendContribution = DEFAULT_GLUCOSE_TREND * (horizonMinutes / 60.0);
        double preBolusTimingContribution = calculatePreBolusTimingContribution(avgBolusToMealMinutes);
        NutritionSummary nutritionSummary = summarizeNutrition(carbsEntries);
        PatternSummary patternSummary = summarizePattern(carbsEntries);

        return PredictionFactors.builder()
                .carbContribution(Math.round(carbContribution * 100.0) / 100.0)
                .insulinContribution(Math.round(insulinContribution * 100.0) / 100.0)
                .baselineContribution(Math.round(baselineContribution * 100.0) / 100.0)
                .trendContribution(Math.round(trendContribution * 100.0) / 100.0)
                .preBolusTimingContribution(Math.round(preBolusTimingContribution * 100.0) / 100.0)
                .avgBolusToMealMinutes(avgBolusToMealMinutes != null ? Math.round(avgBolusToMealMinutes * 10.0) / 10.0 : null)
                .estimatedMealGi(nutritionSummary.avgGi)
                .estimatedMealGl(nutritionSummary.totalGl)
                .absorptionSpeedClass(nutritionSummary.speedClass)
                .absorptionMode(nutritionSummary.absorptionMode)
                .matchedPattern(patternSummary.patternName)
                .bolusStrategy(patternSummary.bolusStrategy)
                .build();
    }
    
    /**
     * Calculate predicted glucose based on current glucose and contributing factors
     */
    private double calculatePredictedGlucose(double currentGlucose, PredictionFactors factors, 
                                           double horizonMinutes) {
        double totalEffect = factors.getCarbContribution() + 
                           factors.getInsulinContribution() + 
                           factors.getBaselineContribution() + 
                           factors.getTrendContribution() +
                           (factors.getPreBolusTimingContribution() != null ? factors.getPreBolusTimingContribution() : 0.0);
        
        double predictedGlucose = currentGlucose + totalEffect;
        
        // Ensure prediction is within reasonable bounds
        return Math.max(1.0, Math.min(25.0, predictedGlucose));
    }
    
    /**
     * Trend of the forecast the user is actually looking at: the change from "now" to the horizon
     * point of {@code path}. Previously derived from carbContribution, a separate analytical
     * formula rather than the path's own model (audit finding F12), so
     * the chip could read "rising" while the curve beside it fell toward hypo. Falls back to the
     * analytical factors only when the path is unexpectedly empty, mirroring twoHourPrediction.
     */
    private String determineTrend(List<PredictionPointDTO> path, double currentGlucose,
                                  PredictionFactors factors, double horizonMinutes) {
        double netEffect;
        if (path != null && !path.isEmpty()) {
            int idx = (int) Math.round(horizonMinutes / PREDICTION_PATH_STEP_MINUTES) - 1;
            idx = Math.max(0, Math.min(idx, path.size() - 1));
            netEffect = path.get(idx).getPredictedGlucose() - currentGlucose;
        } else {
            netEffect = factors.getCarbContribution()
                      + factors.getInsulinContribution()
                      + factors.getBaselineContribution()
                      + factors.getTrendContribution()
                      + (factors.getPreBolusTimingContribution() != null
                            ? factors.getPreBolusTimingContribution() : 0.0);
        }

        if (netEffect > TREND_RISING_THRESHOLD) {
            return "rising";
        } else if (netEffect < TREND_FALLING_THRESHOLD) {
            return "falling";
        } else {
            return "stable";
        }
    }

    private double calculatePreBolusTimingContribution(Double avgBolusToMealMinutes) {
        if (avgBolusToMealMinutes == null) {
            return 0.0;
        }

        // If insulin is too close to meal (or after), expect more post-meal rise.
        if (avgBolusToMealMinutes < 10.0) {
            double delta = (10.0 - avgBolusToMealMinutes) / 10.0;
            return Math.min(PRE_BOLUS_MAX_TIMING_EFFECT, 0.6 + delta * 0.6);
        }

        // 10-25 min pre-bolus is near target range.
        if (avgBolusToMealMinutes <= 25.0) {
            return 0.0;
        }

        // If bolus is much earlier than meal, model slightly stronger insulin effect at horizon.
        double delta = (avgBolusToMealMinutes - 25.0) / 20.0;
        return -Math.min(PRE_BOLUS_MAX_TIMING_EFFECT, delta * 0.6);
    }

    private Double calculateAverageBolusToMealMinutes(List<Note> notes) {
        List<Note> sorted = notes.stream()
                .filter(n -> n.getTimestamp() != null)
                .sorted(Comparator.comparing(Note::getTimestamp))
                .toList();

        List<Double> intervals = new ArrayList<>();
        for (Note meal : sorted) {
            if (meal.getCarbs() == null || meal.getCarbs() <= 0) {
                continue;
            }
            if ("Correction".equalsIgnoreCase(meal.getMeal())) {
                continue;
            }

            Note bolus = sorted.stream()
                    .filter(n -> n.getInsulin() != null && n.getInsulin() > 0 && !n.isLongActing())
                    .filter(n -> n.getTimestamp().isBefore(meal.getTimestamp()) || n.getTimestamp().isEqual(meal.getTimestamp()))
                    .filter(n -> {
                        long minutes = java.time.Duration.between(n.getTimestamp(), meal.getTimestamp()).toMinutes();
                        return minutes >= 0 && minutes <= (long) PRE_BOLUS_MATCH_WINDOW_MINUTES;
                    })
                    .max(Comparator.comparing(Note::getTimestamp))
                    .orElse(null);

            if (bolus != null) {
                double minutes = java.time.Duration.between(bolus.getTimestamp(), meal.getTimestamp()).toMinutes();
                intervals.add(minutes);
            }
        }

        if (intervals.isEmpty()) {
            return null;
        }
        return intervals.stream().mapToDouble(v -> v).average().orElse(PRE_BOLUS_TARGET_MINUTES);
    }
    
    /**
     * Headline confidence from the 2-hour uncertainty [mmol/L].
     * 0 sd maps to 0.95; the population 120-minute prior of 2.3 maps to 0.54; sd of 4.5 or more maps to 0.5.
     * A non-finite or negative sd maps to 0.5. Note count and the current glucose do not enter.
     */
    static double confidenceFromUncertainty(double uncertaintySdMmol) {
        if (!Double.isFinite(uncertaintySdMmol) || uncertaintySdMmol < 0) return 0.5;
        return Math.max(0.5, Math.min(0.95, 1.0 - uncertaintySdMmol / 5.0));
    }
    
    /**
     * Load long-acting (basal) insulin notes far enough back to cover the longest-acting catalog
     * insulin plus its overdue window, so a dose taken yesterday or the day before is included
     * for accurate EGP suppression modelling in the Hovorka path.
     *
     * <p>C3: repository failures propagate deliberately. Returning an empty list here would
     * report zero basal on board as fact.
     */
    private List<Note> getLongActingNotes(UUID userId, LocalDateTime currentTime, Instant replayAt) {
        LocalDateTime since = currentTime.minusHours(BasalInsulinResolver.LOOKBACK_HOURS);
        return notesBetween(userId, since, currentTime, replayAt)
                .stream()
                .filter(Note::isLongActing)
                .toList();
    }

    /**
     * Get recent notes for a user from the last 8 hours.
     * BUG P1 fix: accepts UUID directly so getUserByUsername is only called once per request.
     * BUG L2 fix: window extended from 6 h to 8 h so high-fat/high-protein (HFHP) meals
     * whose absorption peaks at up to 8 h are included in the COB calculation.
     *
     * <p>C3: repository failures propagate. A swallowed exception here produced
     * {@code activeInsulinOnBoard = 0.00} as an HTTP 200, which the iOS client caches - a
     * patient who bolused 30 minutes ago would see "no active insulin" and could stack a
     * correction dose. An error is the only representation that cannot be misread as data.
     */
    private List<Note> getRecentNotes(UUID userId, LocalDateTime currentTime, Instant replayAt) {
        LocalDateTime startTime = currentTime.minusHours(8);
        return notesBetween(userId, startTime, currentTime, replayAt);
    }

    /**
     * The user's notes timed in {@code [from, to]}. For a past forecast ({@code replayAt}) without
     * those entered after it: a meal logged late, at its real time, was not known to that forecast.
     */
    private List<Note> notesBetween(UUID userId, LocalDateTime from, LocalDateTime to, Instant replayAt) {
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(userId, from, to);
        if (replayAt == null) {
            return notes;
        }
        // created_at is written on the JVM clock, not the user's.
        LocalDateTime knownUntil = LocalDateTime.ofInstant(replayAt.plus(REPLAY_CREATED_AT_SLACK), ZoneId.systemDefault());
        return notes.stream()
                .filter(n -> n.getCreatedAt() == null || !n.getCreatedAt().isAfter(knownUntil))
                .toList();
    }

    /**
     * The user's own dosing settings the forecast had to substitute a default for, named for a
     * person to read; empty when it is drawn entirely from their own numbers.
     *
     * <p>The empirical twin's defaults are one person's values - an ISF of 27 mg/dL per U and carb
     * ratios of 7 and 10 g per U - and a carb ratio outside
     * {@link EmpiricalTwinParams#MIN_PLAUSIBLE_CR} to {@link EmpiricalTwinParams#MAX_PLAUSIBLE_CR}
     * is read as missing, so a saved 2.0 g per U falls back as silently as a blank one. The
     * forecast is still returned, because a dashboard with no forecast helps nobody; what changes
     * is that the response now says which part of it is not the user's own.</p>
     *
     * <p>Reported whichever engine drew the path: the Hovorka path reads the same settings through
     * {@link #resolveIsf} and {@code DEFAULT_ISF}, so the same substitution happens there.</p>
     */
    private List<String> uncalibratedDosingInputs(UserSettingsDTO userSettings, LocalDateTime currentTime) {
        return EmpiricalTwinParams.uncalibratedDosingInputs(
                userSettings.getEffectiveIsf(currentTime),
                userSettings.getEffectiveGramsPerUnit(currentTime),
                userSettings.getEffectiveGramsPerUnitByWindow(currentTime));
    }

    /**
     * Activity notes over {@link #ACTIVITY_LOOKBACK_HOURS}, which reaches further back than the 8 h
     * of {@link #getRecentNotes}: the late post-exercise phase opens 7 h after a session ends and
     * closes at 11 h, so a session that ended 9 h ago still shapes the next four hours. Model
     * inputs only - the headline COB and IOB keep reading the 8 h notes.
     */
    private List<Note> getActivityNotes(UUID userId, LocalDateTime currentTime, Instant replayAt) {
        return getModelNotes(userId, currentTime, replayAt).stream()
                .filter(Note::isActivity)
                .toList();
    }

    /**
     * Notes over {@link #ACTIVITY_LOOKBACK_HOURS} for the model's long-tailed terms: the late
     * post-exercise window and alcohol's morning window both open hours after the event that
     * started them. Model inputs only; the headline COB and IOB keep the 8 h window.
     */
    private List<Note> getModelNotes(UUID userId, LocalDateTime currentTime, Instant replayAt) {
        LocalDateTime startTime = currentTime.minusHours(ACTIVITY_LOOKBACK_HOURS);
        return notesBetween(userId, startTime, currentTime, replayAt);
    }
    
    /**
     * Convert a Note with carbs data to a CarbsEntry object
     */
    private CarbsEntry convertNoteToCarbsEntry(Note note) {
        return noteToCarbsEntryMapper.toCarbsEntry(note);
    }

    /**
     * Everything the Hovorka model needs from the meals, beyond the carbs the COB counts:
     * <ul>
     *   <li>carb-free notes that still act on digestion - a salad or eggs eaten first (fiber
     *       slows the carbs that follow, protein/fat drive the GLP-1 ileal brake);</li>
     *   <li>the delayed protein glucose ({@link ProteinGluconeogenesis}) 1.5-3 h after a meal.</li>
     * </ul>
     * Model-only: the headline COB keeps reading the plain {@code carbsEntries}.
     */
    private List<CarbsEntry> modelMealEntries(List<CarbsEntry> carbsEntries, List<Note> recentNotes) {
        List<CarbsEntry> entries = new ArrayList<>(carbsEntries);
        for (Note note : recentNotes) {
            boolean carbFree = note.getCarbs() == null || note.getCarbs() <= 0;
            if (!carbFree || note.isLongActing()
                    || note.getNutritionProfile() == null || note.getNutritionProfile().isBlank()) continue;
            CarbsEntry entry = convertNoteToCarbsEntry(note);
            if (entry != null && hasMacros(entry)) entries.add(entry);
        }
        return ProteinGluconeogenesis.withDelayedProteinGlucose(entries);
    }

    private static boolean hasMacros(CarbsEntry entry) {
        return positive(entry.getFiber()) || positive(entry.getProtein()) || positive(entry.getFat());
    }

    private static boolean positive(Double v) {
        return v != null && v > 0;
    }

    private NutritionSummary summarizeNutrition(List<CarbsEntry> carbsEntries) {
        if (carbsEntries == null || carbsEntries.isEmpty()) {
            return new NutritionSummary(null, null, "DEFAULT", "DEFAULT_DECAY");
        }
        double giWeightedSum = 0.0;
        double giWeight = 0.0;
        double glTotal = 0.0;
        boolean anyEnhanced = false;
        int fast = 0;
        int slow = 0;
        for (CarbsEntry entry : carbsEntries) {
            if ("GI_GL_ENHANCED".equalsIgnoreCase(entry.getAbsorptionMode())) {
                anyEnhanced = true;
            }
            if ("FAST".equalsIgnoreCase(entry.getAbsorptionSpeedClass())) {
                fast++;
            } else if ("SLOW".equalsIgnoreCase(entry.getAbsorptionSpeedClass())) {
                slow++;
            }
            if (entry.getEstimatedGi() != null && entry.getCarbs() != null && entry.getCarbs() > 0) {
                giWeightedSum += entry.getEstimatedGi() * entry.getCarbs();
                giWeight += entry.getCarbs();
            }
            if (entry.getGlycemicLoad() != null) {
                glTotal += entry.getGlycemicLoad();
            }
        }
        String speedClass = fast > slow ? "FAST" : (slow > fast ? "SLOW" : "MEDIUM");
        return new NutritionSummary(
                giWeight > 0 ? Math.round((giWeightedSum / giWeight) * 10.0) / 10.0 : null,
                glTotal > 0 ? Math.round(glTotal * 10.0) / 10.0 : null,
                speedClass,
                anyEnhanced ? "GI_GL_ENHANCED" : "DEFAULT_DECAY"
        );
    }

    private String resolvePathAbsorptionMode(List<CarbsEntry> entries) {
        return entries.stream().anyMatch(e -> "GI_GL_ENHANCED".equalsIgnoreCase(e.getAbsorptionMode()))
                ? "GI_GL_ENHANCED"
                : "DEFAULT_DECAY";
    }

    /**
     * Determine prediction path length in minutes.
     * For HFHP / Dual Wave meals the delayed glucose tail can persist 8-10 h
     * (Warsaw Method, ADA/ISPAD guidelines). Use the longest suggestedDurationHours
     * across active entries, clamped to [240, 480] minutes.
     */
    private int resolvePathDurationMinutes(List<CarbsEntry> entries, Integer minimumMinutes) {
        int base = resolvePathDurationMinutes(entries);
        return minimumMinutes == null ? base
                : Math.min(PREDICTION_PATH_MAX_MINUTES, Math.max(base, minimumMinutes));
    }

    private int resolvePathDurationMinutes(List<CarbsEntry> entries) {
        int maxFromPattern = entries.stream()
                .filter(e -> e.getSuggestedDurationHours() != null)
                .mapToInt(e -> (int) (e.getSuggestedDurationHours() * 60))
                .max()
                .orElse(0);
        return Math.min(PREDICTION_PATH_MAX_MINUTES,
                Math.max(PREDICTION_PATH_MINUTES, maxFromPattern));
    }

    // -- prospective-note builders ---------------------------------------------

    /**
     * Build a {@link CarbsEntry} from a prospective note DTO.
     * Deserialises the nutritionProfileJson (if present) to populate GI/GL/fiber/fat/protein
     * so COB tri-phase decay works correctly for the projected meal.
     */
    private CarbsEntry buildProspectiveCarbsEntry(ProspectiveNoteDTO pn, LocalDateTime noteTime, UUID userUUID) {
        CarbsEntry entry = CarbsEntry.builder()
                .id(UUID.randomUUID())
                .timestamp(noteTime)
                .carbs(pn.getCarbs())
                .insulin(pn.getInsulin() != null ? pn.getInsulin() : 0.0)
                .mealType(pn.getMeal())
                .originalCarbs(pn.getCarbs())
                .userId(userUUID)
                .build();
        entry.setAbsorptionMode("DEFAULT_DECAY");
        // A prospective fast sugar (the carb-advice rescue dose) gets the one rescue profile, as a
        // logged hypo_treatment note does in NoteToCarbsEntryMapper.
        if (Note.TYPE_HYPO_TREATMENT.equals(pn.getType())) {
            return RescueCarbProfile.mark(entry);
        }

        if (featureToggleConfig.isNutritionAwarePredictionEnabled()
                && pn.getNutritionProfileJson() != null
                && !pn.getNutritionProfileJson().isBlank()) {
            try {
                NutritionSnapshot snapshot = objectMapper.readValue(
                        pn.getNutritionProfileJson(), NutritionSnapshot.class);
                entry.setEstimatedGi(snapshot.getEstimatedGi());
                entry.setGlycemicLoad(snapshot.getGlycemicLoad());
                entry.setFiber(snapshot.getFiber());
                entry.setProtein(snapshot.getProtein());
                entry.setFat(snapshot.getFat());
                entry.setAbsorptionSpeedClass(snapshot.getAbsorptionSpeedClass());
                if (snapshot.getAbsorptionMode() != null) {
                    entry.setAbsorptionMode(snapshot.getAbsorptionMode());
                }
                entry.setBolusStrategy(snapshot.getBolusStrategy());
                entry.setSuggestedDurationHours(snapshot.getSuggestedDurationHours());
                entry.setPatternName(snapshot.getPatternName());
                entry.setFattyMeal(snapshot.getFattyMeal());
                entry.setFruit(snapshot.getFruit());
                entry.setFoodShares(che.glucosemonitorbe.service.food.FoodShares.of(snapshot));
            } catch (Exception e) {
                log.warn("Failed to parse nutritionProfileJson for prospective note: {}", e.getMessage());
            }
        }
        return entry;
    }

    /** Build an {@link InsulinDose} from a prospective note DTO. */
    private InsulinDose buildProspectiveInsulinDose(ProspectiveNoteDTO pn, LocalDateTime noteTime, UUID userUUID) {
        InsulinDose.InsulinType type = "Correction".equalsIgnoreCase(pn.getMeal())
                ? InsulinDose.InsulinType.CORRECTION
                : InsulinDose.InsulinType.BOLUS;
        return InsulinDose.builder()
                .id(UUID.randomUUID())
                .timestamp(noteTime)
                .units(pn.getInsulin())
                .type(type)
                .mealType(pn.getMeal())
                .userId(userUUID)
                .build();
    }

    private record NutritionSummary(Double avgGi, Double totalGl, String speedClass, String absorptionMode) {}

    private record PatternSummary(String patternName, String bolusStrategy) {}

    private PatternSummary summarizePattern(List<CarbsEntry> carbsEntries) {
        if (carbsEntries == null || carbsEntries.isEmpty()) return new PatternSummary(null, null);
        // Use the most recent entry that has a matched pattern
        return carbsEntries.stream()
                .filter(e -> e.getPatternName() != null && e.getTimestamp() != null)
                .max(Comparator.comparing(CarbsEntry::getTimestamp))
                .map(e -> new PatternSummary(e.getPatternName(), e.getBolusStrategy()))
                .orElse(new PatternSummary(null, null));
    }
    
    /**
     * Convert a Note with insulin data to an InsulinDose object
     */
    private InsulinDose convertNoteToInsulinDose(
            Note note, java.util.function.Function<String, RapidInsulinIobParameters> curveByCode) {
        // Determine insulin type based on meal type and carbs
        InsulinDose.InsulinType insulinType = determineInsulinType(note);
        // The curve of the insulin this dose was, not of whatever the user has selected today.
        RapidInsulinIobParameters curve = curveByCode != null ? curveByCode.apply(note.getInsulinCode()) : null;
        
        return InsulinDose.builder()
            .id(note.getId())
            .timestamp(note.getTimestamp())
            .units(note.getInsulin())
            .type(insulinType)
            .note(note.getComment())
            .mealType(note.getMeal())
            .userId(note.getUserId())
            .diaHours(curve != null ? curve.diaHours() : null)
            .peakMinutes(curve != null ? curve.peakMinutes() : null)
            .build();
    }
    
    /**
     * Determine insulin type based on note characteristics
     */
    private InsulinDose.InsulinType determineInsulinType(Note note) {
        // If meal type is "Correction" or no carbs, it's a correction dose
        if ("Correction".equalsIgnoreCase(note.getMeal()) ||
            (note.getCarbs() != null && note.getCarbs() == 0.0)) {
            return InsulinDose.InsulinType.CORRECTION;
        }
        
        // If there are carbs with insulin, it's a bolus dose
        if (note.getCarbs() != null && note.getCarbs() > 0) {
            return InsulinDose.InsulinType.BOLUS;
        }
        
        // Default to bolus for other cases
        return InsulinDose.InsulinType.BOLUS;
    }
}
