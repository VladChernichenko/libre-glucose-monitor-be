package che.glucosemonitorbe.watch;

import che.glucosemonitorbe.assistant.advice.CarbAdvice;
import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.config.ForecastReliabilityProperties;
import che.glucosemonitorbe.dto.GlucoseCalculationsResponse;
import che.glucosemonitorbe.dto.HypoEventDTO;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.exception.DosingRefusalReason;
import che.glucosemonitorbe.exception.DosingRefusedException;
import che.glucosemonitorbe.forecast.ForecastReliability;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.HypoEventService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.observer.HypoThresholds;
import che.glucosemonitorbe.watch.WatchStrip.ActivityEstimate;
import che.glucosemonitorbe.watch.WatchStrip.GlucosePoint;
import che.glucosemonitorbe.watch.WatchStrip.Kind;
import che.glucosemonitorbe.watch.WatchStrip.Reason;
import che.glucosemonitorbe.watch.WatchStrip.State;
import che.glucosemonitorbe.watch.WatchStrip.Suggestion;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Decides the dashboard watch strip (spec §6.2-§6.3) from the forecast response just computed.
 * Rules run in order, the first match wins; the client's own glucose is never used, only the
 * fresh stored CGM reading.
 *
 * <p>When the response says the forecast isn't reliable ({@link ForecastReliability#shown()} false),
 * nothing priced off the forecast is shown: no high banner, no correction, no landing and no
 * forecast-based low warning (fast carbs advised, a dip ahead) and no "Watching" banner, unless
 * {@code app.forecast-reliability.keep-low-warnings} is true. Lows from the current reading always
 * show. The no-flicker hold is
 * bypassed while the forecast is hidden, so an earlier high banner cannot stay on screen.</p>
 */
@Service
public class WatchStripService {

    static final int CHECK_MINUTES = 15;
    static final int CALM_CHECK_MINUTES = 60;
    static final int NOTE_LOOKBACK_HOURS = 4;
    static final int HORIZON_MINUTES = 240;
    static final int HOLDING_MINUTES = 60;
    static final double DIP_MMOL = 4.5;
    static final double HIGH_MMOL = 10.0;
    static final double MIN_DOSE_UNITS = 0.5;
    static final int RAPID_INSULIN_LOOKBACK_HOURS = 2;
    /** Tolerates a dose logged slightly ahead of the client clock. */
    static final int RAPID_INSULIN_LOOKAHEAD_MINUTES = 15;
    static final int HIGH_CHECK_MINUTES = 60;
    static final double CALM_MIN_IOB = 0.3;
    static final double CALM_MIN_COB = 5.0;
    static final double CALM_MIN_CARBS_G = 10.0;
    static final int DEFAULT_RESCUE_CARBS_G = 15;
    /** Rescue carbs this recent (either side of now, for clock skew) are still landing: don't stack more. */
    static final int RESCUE_WINDOW_MINUTES = 15;
    /** Client and stored readings further apart than this mean the forecast's anchor is in doubt. */
    static final double READING_MISMATCH_MMOL = 0.3;
    static final String READING_MISMATCH = "READING_MISMATCH";

    private final CgmFreshnessService cgmFreshness;
    private final HypoEventService hypoEvents;
    private final NoteRepository notes;
    private final UserSettingsService settings;
    private final InsulinCalculatorService calculator;
    private final TwinIsfService twinIsf;
    private final DigitalTwinService digitalTwin;
    private final WatchStateHold hold;
    private final Clock clock;

    /** Optional: null drops the forecast-based low warnings while a forecast is hidden. */
    private ForecastReliabilityProperties reliabilityProperties;

    @Autowired(required = false)
    void setReliabilityProperties(ForecastReliabilityProperties reliabilityProperties) {
        this.reliabilityProperties = reliabilityProperties;
    }

    @Autowired
    public WatchStripService(CgmFreshnessService cgmFreshness, HypoEventService hypoEvents,
                             NoteRepository notes, UserSettingsService settings,
                             InsulinCalculatorService calculator, TwinIsfService twinIsf, WatchStateHold hold,
                             DigitalTwinService digitalTwin) {
        this(cgmFreshness, hypoEvents, notes, settings, calculator, twinIsf, hold, digitalTwin, Clock.systemUTC());
    }

    WatchStripService(CgmFreshnessService cgmFreshness, HypoEventService hypoEvents,
                      NoteRepository notes, UserSettingsService settings,
                      InsulinCalculatorService calculator, TwinIsfService twinIsf, WatchStateHold hold,
                      DigitalTwinService digitalTwin, Clock clock) {
        this.cgmFreshness = cgmFreshness;
        this.hypoEvents = hypoEvents;
        this.notes = notes;
        this.settings = settings;
        this.calculator = calculator;
        this.twinIsf = twinIsf;
        this.hold = hold;
        this.digitalTwin = digitalTwin;
        this.clock = clock;
    }

    /** @param resp the dashboard response; its {@code calculatedAt} is the strip's "now" */
    public Optional<WatchStrip> evaluate(UUID userId, GlucoseCalculationsResponse resp) {
        // 1. Freshness is about the real clock, not the client's wall time.
        Optional<CgmReadingDTO> fresh = cgmFreshness.freshReading(userId, clock.instant());
        if (fresh.isEmpty()) {
            hold.clear(userId);
            return Optional.empty();
        }
        // The hold counts per stored reading, so repeated polls of one reading never count twice.
        ActivityEstimate estimate = digitalTwin.activeActivityGains(userId).isPresent()
                ? ActivityEstimate.LEARNED : ActivityEstimate.DEFAULT;
        WatchStrip candidate = decide(userId, resp, fresh.get().mmol())
                .map(st -> new WatchStrip(st.state(), st.reason(), st.suggestion(), st.low(), st.landing(),
                        st.iob(), st.cob(), st.nextCheckAt(), estimate))
                .orElse(null);
        Optional<WatchStrip> shown = hold.apply(userId, fresh.get().timestamp(), resp.getCalculatedAt(), candidate);
        if (forecastHidden(resp) && shown.isPresent() && shown.get() != candidate) {
            // A held strip was decided from an earlier forecast; with this one hidden, show only what
            // the rules produce now.
            hold.clear(userId);
            return Optional.ofNullable(candidate);
        }
        return reconcileHighWithForecast(userId, resp, candidate, shown);
    }

    /**
     * A held {@link State#URGENT_HIGH} keeps the old strip for anti-flicker, including its landing
     * mmol. The dashboard chart always shows the live {@code predictionPath}, so without this step
     * the banner can say "High ahead: 12.2" while the 4 h forecast on screen is already ~8.8
     * (e.g. after a note delete). Drop the held HIGH when the live 2 h/4 h points are no longer
     * both above {@link #HIGH_MMOL}; while they still are, refresh landing to the current 4 h value.
     */
    private Optional<WatchStrip> reconcileHighWithForecast(UUID userId, GlucoseCalculationsResponse resp,
                                                           WatchStrip candidate, Optional<WatchStrip> shown) {
        if (shown.isEmpty() || shown.get().state() != State.URGENT_HIGH) return shown;
        if (!staysHigh(resp)) {
            hold.clear(userId);
            return Optional.ofNullable(candidate);
        }
        Double fourHour = resp.getFourHourPrediction();
        LocalDateTime now = resp.getCalculatedAt();
        if (fourHour == null || now == null) return shown;
        WatchStrip strip = shown.get();
        GlucosePoint landing = new GlucosePoint(now.plusMinutes(HORIZON_MINUTES), fourHour);
        if (strip.landing() != null
                && strip.landing().at().equals(landing.at())
                && Math.abs(strip.landing().mmol() - fourHour) < 0.05) {
            return shown;
        }
        return Optional.of(new WatchStrip(strip.state(), strip.reason(), strip.suggestion(), strip.low(),
                landing, strip.iob(), strip.cob(), strip.nextCheckAt(), strip.activityEstimate()));
    }

    private static boolean staysHigh(GlucoseCalculationsResponse resp) {
        Double twoHour = resp.getTwoHourPrediction();
        Double fourHour = resp.getFourHourPrediction();
        return twoHour != null && twoHour > HIGH_MMOL && fourHour != null && fourHour > HIGH_MMOL;
    }

    /** False when the forecast was cut short of {@code minutes} ahead. */
    private static boolean reaches(GlucoseCalculationsResponse resp, int minutes) {
        Integer horizon = resp.getForecastHorizonMinutes();
        return horizon == null || horizon >= minutes;
    }

    /** The forecast isn't reliable enough to show (see {@link ForecastReliability}). */
    static boolean forecastHidden(GlucoseCalculationsResponse resp) {
        ForecastReliability r = resp.getForecastReliability();
        return (r != null && !r.shown()) || Integer.valueOf(0).equals(resp.getForecastHorizonMinutes());
    }

    private boolean keepLowWarnings() {
        return reliabilityProperties != null && reliabilityProperties.isKeepLowWarnings();
    }

    private Optional<WatchStrip> decide(UUID userId, GlucoseCalculationsResponse resp, double reading) {
        LocalDateTime now = resp.getCalculatedAt();
        boolean hidden = forecastHidden(resp);
        List<PredictionPointDTO> forecast = resp.getPredictionPath();
        Double iob = resp.getActiveInsulinOnBoard();
        Double cob = resp.getActiveCarbsOnBoard();

        // 2. Low now, or an open hypo event. Rescue carbs already taken get their 15 min to land
        // before more are suggested: stacking rescues is how a low turns into a rebound high.
        if (reading < HypoThresholds.HYPO_MMOL || hypoEvents.findOpenEvent(userId).isPresent()) {
            Optional<LocalDateTime> rescueRecheck = rescueRecheck(userId, now);
            if (rescueRecheck.isPresent()) {
                return Optional.of(low(Reason.TREATING_LOW, noAction(), null, rescueRecheck.get(), iob, cob));
            }
            UserSettingsDTO s = settings.getUserSettings(userId);
            int rescue = s != null && s.getRescueCarbsG() != null ? s.getRescueCarbsG() : DEFAULT_RESCUE_CARBS_G;
            return Optional.of(low(Reason.LOW_NOW, new Suggestion(Kind.CARBS, rescue, null, null, null, null, null, null),
                    null, now.plusMinutes(CHECK_MINUTES), iob, cob));
        }

        // 3. Treated, but not yet recovered and holding.
        Optional<HypoEventDTO> treated = hypoEvents.findUnrecoveredConfirmed(userId);
        if (treated.isPresent() && !(reading >= HypoThresholds.RECOVERY_MMOL
                && reaches(resp, HOLDING_MINUTES)
                && holdsAbove(forecast, now, HOLDING_MINUTES, HypoThresholds.RECOVERY_MMOL))) {
            return Optional.of(low(Reason.TREATING_LOW, noAction(), null,
                    now.plusMinutes(CHECK_MINUTES), iob, cob));
        }

        // 4. Fast carbs advised, or still landing.
        CarbAdvice advice = resp.getCarbAdvice();
        if (advice != null && (!hidden || keepLowWarnings())) {
            GlucosePoint lowPoint = new GlucosePoint(advice.minWithoutAt(), advice.minWithout());
            if (advice.state() == CarbAdvice.State.TAKE_NOW) {
                return Optional.of(low(Reason.FORECAST_LOW,
                        new Suggestion(Kind.CARBS, advice.grams(), null, null, null, null, advice.minWith(), null),
                        lowPoint, advice.recheckAt(), iob, cob));
            }
            return Optional.of(low(Reason.CARBS_LANDING,
                    new Suggestion(Kind.NO_ACTION, advice.landingGrams(), null, null, null, null, null, null),
                    lowPoint, advice.recheckAt(), iob, cob));
        }

        // 5. High and staying high: both the 2 h and the 4 h forecast above the high threshold.
        Double twoHour = resp.getTwoHourPrediction();
        Double fourHour = resp.getFourHourPrediction();
        if (!hidden && twoHour != null && twoHour > HIGH_MMOL && fourHour != null && fourHour > HIGH_MMOL) {
            return Optional.of(high(userId, now, reading, resp.getCurrentGlucose(), fourHour, iob, cob));
        }

        // 6. Calm: a recent dose, meal or activity that is still acting.
        boolean acting = (iob != null && iob >= CALM_MIN_IOB) || (cob != null && cob >= CALM_MIN_COB);
        if (acting && hasRecentTrigger(userId, now)) {
            WatchStrip calm = calm(userId, forecast, now, reading, resp.getCurrentGlucose(), iob, cob,
                    reaches(resp, HORIZON_MINUTES));
            if (hidden && !(calm.reason() == Reason.DIP_AHEAD && keepLowWarnings())) {
                // No "Watching" banner without a forecast to watch with.
                return Optional.empty();
            }
            return Optional.of(calm);
        }
        if (hidden) {
            return Optional.empty();
        }

        // 7. Nothing acting, but the forecast still lands above target by a dose worth taking: the goal
        // is always target, so the green banner appears with the correction. Otherwise nothing.
        WatchStrip idle = calm(userId, forecast, now, reading, resp.getCurrentGlucose(), iob, cob,
                reaches(resp, HORIZON_MINUTES));
        if (idle.reason() == Reason.WATCHING && idle.suggestion().kind() == Kind.INSULIN) {
            return Optional.of(new WatchStrip(idle.state(), Reason.ABOVE_TARGET, idle.suggestion(), idle.low(),
                    idle.landing(), iob, cob, idle.nextCheckAt(), idle.activityEstimate()));
        }
        return Optional.empty();
    }

    /** Red banner: forecast stays above 10. A correction too small to take reads "small rise". */
    private WatchStrip high(UUID userId, LocalDateTime now, double reading, Double clientReading,
                            double landing, Double iob, Double cob) {
        GlucosePoint landingPoint = new GlucosePoint(now.plusMinutes(HORIZON_MINUTES), landing);
        LocalDateTime next = now.plusMinutes(HIGH_CHECK_MINUTES);
        Suggestion s = priceCorrection(userId, now, reading, clientReading, landing);
        Reason reason = s.kind() == Kind.NO_ACTION ? Reason.SMALL_RISE : Reason.HIGH_FORECAST;
        return highStrip(reason, s, landingPoint, next, iob, cob);
    }

    /**
     * Correction priced from where the forecast lands; no trend term enters the dose. INSULIN with
     * the units still missing to reach target, NO_ACTION when under 0.5 U, or REFUSED with its code.
     */
    private Suggestion priceCorrection(UUID userId, LocalDateTime now, double reading, Double clientReading,
                                       double landing) {
        // Rapid insulin from the last 2 h is already in the forecast: the correction is what is still
        // missing on top of it, and the banner shows the sum (taken + new).
        double taken = notes.findByUserIdAndTimestampBetween(userId,
                        now.minusHours(RAPID_INSULIN_LOOKBACK_HOURS), now.plusMinutes(RAPID_INSULIN_LOOKAHEAD_MINUTES)).stream()
                .filter(n -> n.getInsulin() != null && n.getInsulin() > 0
                        && !Note.TYPE_LONG_ACTING.equals(n.getType()))
                .mapToDouble(Note::getInsulin)
                .sum();
        Double takenUnits = taken > 0 ? taken : null;
        // The forecast was run from the client's reading, the dose would be priced from the stored
        // one: when they disagree the landing is not trustworthy enough to dose from.
        if (clientReading != null && Math.abs(clientReading - reading) > READING_MISMATCH_MMOL) {
            return refused(READING_MISMATCH);
        }
        try {
            UserSettingsDTO s = settings.getUserSettings(userId);
            if (s == null) {
                throw new DosingRefusedException(DosingRefusalReason.SETTINGS_INVALID,
                        "no user settings");
            }
            double target = s.getTargetGlucoseMmol() != null
                    ? s.getTargetGlucoseMmol() : UserSettingsDTO.DEFAULT_TARGET_GLUCOSE_MMOL;
            double isf = twinIsf.effectiveIsf(userId, s, now);
            double raw = calculator.calculateForecastCorrection(userId.toString(), reading, landing, target, isf, taken, now);
            double units = Math.floor(raw * 2) / 2;
            if (units < MIN_DOSE_UNITS) {
                return noAction();
            }
            return new Suggestion(Kind.INSULIN, null, units, null, target, isf, null, takenUnits);
        } catch (DosingRefusedException e) {
            return refused(e.getReason().name());
        }
    }

    private static WatchStrip highStrip(Reason reason, Suggestion suggestion, GlucosePoint landing,
                                        LocalDateTime nextCheckAt, Double iob, Double cob) {
        return new WatchStrip(State.URGENT_HIGH, reason, suggestion, null, landing, iob, cob,
                nextCheckAt, ActivityEstimate.DEFAULT);
    }

    private static WatchStrip low(Reason reason, Suggestion suggestion, GlucosePoint lowPoint,
                                  LocalDateTime nextCheckAt, Double iob, Double cob) {
        return new WatchStrip(State.URGENT_LOW, reason, suggestion, lowPoint, null, iob, cob,
                nextCheckAt, ActivityEstimate.DEFAULT);
    }

    private static Suggestion noAction() {
        return new Suggestion(Kind.NO_ACTION, null, null, null, null, null, null, null);
    }

    private static Suggestion refused(String code) {
        return new Suggestion(Kind.REFUSED, null, null, code, null, null, null, null);
    }

    /**
     * When rescue carbs are already landing: the next check, 15 min after the newest
     * {@code hypo_treatment} note in [now - 15, now + 15]. An unrecovered CONFIRMED event whose
     * rescue note can no longer be found also counts, with its time unknown (now + 15). Empty when
     * nothing was taken recently, so more carbs are due.
     */
    private Optional<LocalDateTime> rescueRecheck(UUID userId, LocalDateTime now) {
        LocalDateTime from = now.minusMinutes(RESCUE_WINDOW_MINUTES);
        LocalDateTime to = now.plusMinutes(RESCUE_WINDOW_MINUTES);
        Optional<LocalDateTime> newest = notes.findByUserIdAndTimestampBetween(userId, from, to).stream()
                .filter(Note::isHypoTreatment)
                .map(Note::getTimestamp)
                .filter(t -> t != null && !t.isBefore(from) && !t.isAfter(to))
                .max(Comparator.naturalOrder());
        if (newest.isPresent()) {
            return Optional.of(newest.get().plusMinutes(CHECK_MINUTES));
        }
        // A confirmed event's rescue note normally sits in the window above. Found outside it, the
        // rescue is older than 15 min and has had its chance; not found at all, its time is unknown.
        boolean confirmedWithoutNote = hypoEvents.findUnrecoveredConfirmed(userId)
                .filter(e -> e.noteId() == null || notes.findById(e.noteId()).isEmpty())
                .isPresent();
        return confirmedWithoutNote ? Optional.of(now.plusMinutes(CHECK_MINUTES)) : Optional.empty();
    }

    private WatchStrip calm(UUID userId, List<PredictionPointDTO> forecast, LocalDateTime now, double reading,
                            Double clientReading, Double iob, Double cob, boolean hasLanding) {
        LocalDateTime hourAhead = now.plusMinutes(CALM_CHECK_MINUTES);
        List<PredictionPointDTO> valid = valid(forecast);
        GlucosePoint landing = !hasLanding ? null : valid.stream()
                .filter(p -> !p.getTimestamp().isAfter(now.plusMinutes(HORIZON_MINUTES)))
                .max(Comparator.comparing(PredictionPointDTO::getTimestamp))
                .or(() -> valid.stream().max(Comparator.comparing(PredictionPointDTO::getTimestamp)))
                .map(WatchStripService::point)
                .orElse(null);

        List<PredictionPointDTO> window = valid.stream()
                .filter(p -> p.getTimestamp().isAfter(now)
                        && !p.getTimestamp().isAfter(now.plusMinutes(HORIZON_MINUTES)))
                .toList();
        Optional<PredictionPointDTO> min = window.stream()
                .min(Comparator.comparingDouble(PredictionPointDTO::getPredictedGlucose));
        if (min.isPresent() && min.get().getPredictedGlucose() < DIP_MMOL) {
            LocalDateTime at = min.get().getTimestamp();
            return calmStrip(Reason.DIP_AHEAD, point(min.get()), landing, earlier(hourAhead, at), iob, cob);
        }
        // A peak is only worth a sooner check when it is a real rise: above the stored reading and
        // not the first window point. A flat or falling forecast has no peak, so check in an hour.
        LocalDateTime next = hourAhead;
        Optional<PredictionPointDTO> peak = window.stream()
                .max(Comparator.comparingDouble(PredictionPointDTO::getPredictedGlucose));
        if (peak.isPresent() && peak.get().getPredictedGlucose() > reading
                && !peak.get().getTimestamp().equals(window.get(0).getTimestamp())) {
            next = earlier(hourAhead, peak.get().getTimestamp());
        }
        // Landing above target but under the red threshold: the green banner quietly carries the
        // correction. Refusals and sub-0.5 U stay off it; the red banner is where those are shown.
        Suggestion suggestion = noAction();
        if (landing != null) {
            Suggestion priced = priceCorrection(userId, now, reading, clientReading, landing.mmol());
            if (priced.kind() == Kind.INSULIN) suggestion = priced;
        }
        return calmStrip(Reason.WATCHING, suggestion, null, landing, next, iob, cob);
    }

    private static WatchStrip calmStrip(Reason reason, GlucosePoint low, GlucosePoint landing,
                                        LocalDateTime nextCheckAt, Double iob, Double cob) {
        return calmStrip(reason, noAction(), low, landing, nextCheckAt, iob, cob);
    }

    private static WatchStrip calmStrip(Reason reason, Suggestion suggestion, GlucosePoint low,
                                        GlucosePoint landing, LocalDateTime nextCheckAt, Double iob, Double cob) {
        return new WatchStrip(State.CALM, reason, suggestion, low, landing, iob, cob,
                nextCheckAt, ActivityEstimate.DEFAULT);
    }

    private static LocalDateTime earlier(LocalDateTime a, LocalDateTime b) {
        return a.isBefore(b) ? a : b;
    }

    private static GlucosePoint point(PredictionPointDTO p) {
        return new GlucosePoint(p.getTimestamp(), p.getPredictedGlucose());
    }

    private static List<PredictionPointDTO> valid(List<PredictionPointDTO> forecast) {
        if (forecast == null) return List.of();
        return forecast.stream()
                .filter(p -> p.getTimestamp() != null && p.getPredictedGlucose() != null)
                .toList();
    }

    /** True when the window is non-empty and every forecast point in (now, now + minutes] is at or above {@code floor}. */
    private static boolean holdsAbove(List<PredictionPointDTO> forecast, LocalDateTime now,
                                      int minutes, double floor) {
        LocalDateTime until = now.plusMinutes(minutes);
        List<PredictionPointDTO> window = valid(forecast).stream()
                .filter(p -> p.getTimestamp().isAfter(now) && !p.getTimestamp().isAfter(until))
                .toList();
        // No forecast evidence is not "holding".
        return !window.isEmpty() && window.stream().allMatch(p -> p.getPredictedGlucose() >= floor);
    }

    /**
     * A note in the last 4 h that can still be acting: rapid insulin, a meal of 10 g or more, or
     * activity. Rescue carbs ({@code hypo_treatment}) belong to the low states, not to CALM.
     */
    private boolean hasRecentTrigger(UUID userId, LocalDateTime now) {
        return notes.findByUserIdAndTimestampBetween(userId, now.minusHours(NOTE_LOOKBACK_HOURS), now).stream()
                .anyMatch(n -> {
                    if (Note.TYPE_ACTIVITY.equals(n.getType())) return true;
                    boolean rapid = n.getInsulin() != null && n.getInsulin() > 0
                            && !Note.TYPE_LONG_ACTING.equals(n.getType());
                    boolean meal = !n.isHypoTreatment() && n.getCarbs() != null
                            && n.getCarbs() >= CALM_MIN_CARBS_G;
                    return rapid || meal;
                });
    }
}
