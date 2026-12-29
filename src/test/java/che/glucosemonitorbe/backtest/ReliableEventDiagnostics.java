package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.hovorka.ActivityProvider;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Event;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.WindowScaleFitter;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** Why a replay has few reliable events: the real engine's count, again with one obstacle lifted at a time. */
final class ReliableEventDiagnostics {

    private static final int ALL_ANCHORS = 1_000_000;

    private ReliableEventDiagnostics() {}

    /**
     * Distinct reliable events of the train part, as they are and with one obstacle lifted at a time.
     *
     * @param unflagged the train part of a run with glycemic-event detection off
     */
    static void print(PredictionReplayEngine train, PredictionReplayEngine unflagged) {
        UnaryOperator<Event> same = e -> e;
        UnaryOperator<Event> noActivity = e -> with(e, e.rescue(), null);
        UnaryOperator<Event> allLabelled = e -> !e.longActing() && e.insulin() > 0 && e.carbs() == 0
                ? e.asCorrection() : e;
        UnaryOperator<Event> noRescue = e -> with(e, false, e.activityMin());
        Consumer<PredictionReplayEngine.Config> asIs = cfg -> { };
        System.out.println("reliable events in train (as is):        " + events(train));
        System.out.println("  every anchor, no 250 cap:              "
                + events(variant(train, cfg -> cfg.maxAnchors = ALL_ANCHORS, same)));
        System.out.println("  activity ignored:                      " + events(variant(train, asIs, noActivity)));
        System.out.println("  hypo treatments counted as plain food: " + events(variant(train, asIs, noRescue)));
        System.out.println("  carb-free boluses all labelled:        " + events(variant(train, asIs, allLabelled)));
        System.out.println("  unexplained moves ignored:             " + events(unflagged));
        System.out.println("  all five lifted:                       " + events(variant(unflagged,
                cfg -> cfg.maxAnchors = ALL_ANCHORS, e -> allLabelled.apply(noRescue.apply(noActivity.apply(e))))));
    }

    private static Event with(Event e, boolean rescue, Integer activityMin) {
        return new Event(e.epochMs(), e.carbs(), e.insulin(), e.longActing(), e.protein(), e.fat(), e.fiber(),
                rescue, e.gi(), e.correction(), e.insulinCode(), e.foodShares(), activityMin);
    }

    /** {@code regime -> window -> distinct events}, as {@link WindowScaleFitter} counts them. */
    private static Map<String, Map<String, Long>> events(PredictionReplayEngine engine) {
        Map<String, Map<String, Long>> out = new TreeMap<>();
        engine.replay(TwinScales.neutral()).stream().filter(s -> s.eventMs() != null)
                .map(s -> List.of(s.regime().name(), String.valueOf(s.window()), s.eventMs().toString())).distinct()
                .forEach(e -> out.computeIfAbsent(e.get(0), k -> new TreeMap<>()).merge(e.get(1), 1L, Long::sum));
        return out;
    }

    /** The same engine over changed events or config; diagnostics only, so it reads the engine's fields. */
    @SuppressWarnings("unchecked")
    private static PredictionReplayEngine variant(PredictionReplayEngine engine,
                                                  Consumer<PredictionReplayEngine.Config> change,
                                                  UnaryOperator<Event> event) {
        PredictionReplayEngine.Config own = (PredictionReplayEngine.Config) field(engine, "cfg");
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.basalDurationHours = own.basalDurationHours;
        cfg.curveByCode = own.curveByCode;
        cfg.foodFactors = own.foodFactors;
        cfg.unexplained = own.unexplained;
        cfg.labelReliableEvents = true;
        change.accept(cfg);
        long[] times = (long[]) field(engine, "cgmT");
        double[] values = (double[]) field(engine, "cgmG");
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int i = 0; i < times.length; i++) cgm.add(new PredictionReplayEngine.Reading(times[i], values[i]));
        return new PredictionReplayEngine(
                (HovorkaGlucosePredictionService) field(engine, "predictor"),
                (HovorkaParameters) field(engine, "baseParams"),
                (RapidInsulinIobParameters) field(engine, "rapidIob"),
                engine.settings(), (UUID) field(engine, "userId"), cgm,
                ((List<Event>) field(engine, "sortedEvents")).stream().map(event).toList(), cfg,
                (ActivityProvider) field(engine, "activityProvider"),
                (ZoneId) field(engine, "userZone"));
    }

    private static Object field(Object target, String name) {
        return ReflectionTestUtils.getField(target, name);
    }
}
