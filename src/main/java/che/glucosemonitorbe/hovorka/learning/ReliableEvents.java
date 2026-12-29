package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.service.CarbsOnBoardService;

import java.time.LocalDateTime;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Picks the dose a per-window scale may be fitted from at a replay anchor. It only labels anchors:
 * nothing here reaches the predictor.
 */
final class ReliableEvents {

    /** How long a dose or meal counts as acting on an anchor. */
    private static final long ACTIVE_MS = 3 * 3600_000L;
    private static final long ACTIVITY_LOOKBACK_MS = 6 * 3600_000L;
    /** How far a meal's separately logged bolus may sit from it. */
    private static final long MEAL_BOLUS_TOLERANCE_MS = 30 * 60_000L;
    private static final long MAX_CGM_GAP_MS = 20 * 60_000L;
    /** A correction needs no other rapid dose this close, either side. */
    private static final long CORRECTION_ISOLATION_MS = 90 * 60_000L;
    private static final double MAX_CORRECTION_COB_G = 10.0;
    /** Carbs a note needs to count as a meal: to drive a ratio event, or to spoil another's. */
    private static final double MEAL_MIN_G = 10.0;

    /** The app's own carbs-on-board model; its settings service is unused when settings are passed in. */
    private static final CarbsOnBoardService COB = new CarbsOnBoardService(null);

    private final PredictionReplayEngine.Config cfg;
    private final RapidInsulinIobParameters rapidIob;
    private final UserSettingsDTO settings;
    private final java.time.ZoneId userZone;
    private final long[] cgmT;
    private final double[] cgmG;
    /** Time of the dose behind each driver judged so far, by identity: equal events are two doses. */
    private final Map<PredictionReplayEngine.Event, Optional<Long>> corrections = new IdentityHashMap<>();
    private final Map<PredictionReplayEngine.Event, Optional<Long>> meals = new IdentityHashMap<>();

    ReliableEvents(PredictionReplayEngine.Config cfg, RapidInsulinIobParameters rapidIob, UserSettingsDTO settings,
                   java.time.ZoneId userZone, long[] cgmT, double[] cgmG) {
        this.cfg = cfg;
        this.rapidIob = rapidIob;
        this.settings = settings != null ? settings : new UserSettingsDTO();
        this.userZone = userZone;
        this.cgmT = cgmT;
        this.cgmG = cgmG;
    }

    /**
     * Time of the trusted correction, or of the meal's bolus, at the anchor {@code t0}: the latest
     * one up to it, else the first after it. Null in any other regime, or when the data around it
     * cannot isolate that dose. {@code events} must be the same at every call: a dose is judged once.
     */
    Long eventMs(long t0, Regime regime, List<PredictionReplayEngine.Event> events) {
        if (regime != Regime.CORRECTION && regime != Regime.MEAL) return null;
        long end = t0 + cfg.horizonMin * 60_000L;
        PredictionReplayEngine.Event driver = null;
        for (PredictionReplayEngine.Event n : events) {
            if (activeWithin(n, t0 - ACTIVITY_LOOKBACK_MS, end)) return null;
            boolean near = n.epochMs() >= t0 - ACTIVE_MS && n.epochMs() <= end;
            if (!near || n.longActing()) continue;
            if (n.rescue()) return null;
            boolean drives = regime == Regime.MEAL ? n.carbs() >= MEAL_MIN_G : n.insulin() > 0;
            if (drives && (driver == null || n.epochMs() <= t0)) driver = n;
        }
        if (driver == null) return null;
        Long doseMs = (regime == Regime.CORRECTION ? corrections : meals)
                .computeIfAbsent(driver, d -> Optional.ofNullable(isolatedDoseMs(d, regime, events))).orElse(null);
        if (doseMs == null) return null;
        long from = Math.min(t0, doseMs);
        return hasCgmGap(from, end) || unexplained(from, end) ? null : doseMs;
    }

    /** The part of the verdict that is the same at every anchor: the dose's time, or null if it is not isolated. */
    private Long isolatedDoseMs(PredictionReplayEngine.Event driver, Regime regime,
                                List<PredictionReplayEngine.Event> events) {
        PredictionReplayEngine.Event dose = driver.insulin() > 0 ? driver : separateBolus(driver, events);
        if (dose == null) return null;
        long start = Math.min(driver.epochMs(), dose.epochMs());
        RapidInsulinIobParameters curve = curveOf(dose);
        if (curve == null) return null;
        long actionEnd = dose.epochMs() + Math.round(curve.diaHours() * 3600_000L);
        if (!hasReading(start) || !hasReading(actionEnd) || disturbed(start, actionEnd, events)) return null;
        boolean isolated = regime == Regime.CORRECTION
                ? correctionIsAlone(driver, events) : isOnlyMeal(driver, dose.epochMs(), actionEnd, events);
        return isolated ? dose.epochMs() : null;
    }

    private boolean correctionIsAlone(PredictionReplayEngine.Event dose, List<PredictionReplayEngine.Event> events) {
        LocalDateTime at = PredictionReplayEngine.toLdt(dose.epochMs(), userZone);
        List<CarbsEntry> eaten = new java.util.ArrayList<>();
        for (PredictionReplayEngine.Event n : events) {
            if (n != dose && !n.longActing() && n.insulin() > 0
                    && Math.abs(n.epochMs() - dose.epochMs()) <= CORRECTION_ISOLATION_MS) {
                return false;
            }
            if (n.carbs() > 0 && n.epochMs() <= dose.epochMs()) {
                CarbsEntry entry = CarbsEntry.builder()
                        .timestamp(PredictionReplayEngine.toLdt(n.epochMs(), userZone)).carbs(n.carbs()).build();
                if (n.rescue()) RescueCarbProfile.mark(entry);
                eaten.add(entry);
            }
        }
        return COB.calculateTotalCarbsOnBoard(eaten, at, settings) < MAX_CORRECTION_COB_G;
    }

    /**
     * Whether {@code meal} is the only meal the dose could have covered or been overtaken by. The
     * verdict belongs to the dose, so it is the same at every anchor.
     */
    private static boolean isOnlyMeal(PredictionReplayEngine.Event meal, long doseMs, long actionEnd,
                                      List<PredictionReplayEngine.Event> events) {
        return events.stream().noneMatch(n -> n != meal && !n.rescue() && n.carbs() >= MEAL_MIN_G
                && n.epochMs() >= doseMs - MEAL_BOLUS_TOLERANCE_MS && n.epochMs() <= actionEnd);
    }

    /** A hypo treatment or physical activity within {@code [from, to]}. */
    private static boolean disturbed(long from, long to, List<PredictionReplayEngine.Event> events) {
        return events.stream().anyMatch(n -> activeWithin(n, from, to)
                || n.rescue() && n.epochMs() >= from && n.epochMs() <= to);
    }

    private static boolean activeWithin(PredictionReplayEngine.Event n, long from, long to) {
        return n.activityMin() != null && n.epochMs() <= to && n.epochMs() + n.activityMin() * 60_000L >= from;
    }

    /** The first carb-free rapid bolus logged around a meal that carries no insulin itself. */
    private static PredictionReplayEngine.Event separateBolus(PredictionReplayEngine.Event meal,
                                                              List<PredictionReplayEngine.Event> events) {
        for (PredictionReplayEngine.Event n : events) {
            if (!n.longActing() && n.insulin() > 0 && n.carbs() == 0
                    && Math.abs(n.epochMs() - meal.epochMs()) <= MEAL_BOLUS_TOLERANCE_MS) {
                return n;
            }
        }
        return null;
    }

    private RapidInsulinIobParameters curveOf(PredictionReplayEngine.Event dose) {
        RapidInsulinIobParameters own = cfg.curveByCode != null
                ? cfg.curveByCode.apply(dose.insulinCode()) : null;
        return own != null ? own : rapidIob;
    }

    private boolean hasReading(long at) {
        return PredictionReplayEngine.nearest(cgmT, cgmG, at, cfg.alignToleranceMs) != null;
    }

    /** Whether the sensor was silent for more than {@link #MAX_CGM_GAP_MS} within {@code [from, to]}. */
    private boolean hasCgmGap(long from, long to) {
        long last = from;
        for (long t : cgmT) {
            if (t < from) continue;
            if (t > to) break;
            if (t - last > MAX_CGM_GAP_MS) return true;
            last = t;
        }
        return to - last > MAX_CGM_GAP_MS;
    }

    private boolean unexplained(long from, long to) {
        return cfg.unexplained.stream().anyMatch(r -> r.fromMs() <= to && r.toMs() >= from);
    }
}
