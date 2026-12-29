package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.MealWindow;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleFunction;
import java.util.function.Predicate;

/**
 * Fits per-meal-window ISF and carb scales from the anchors a reliable event drives, with the same
 * robust fit and prior as {@link DigitalTwinCalibrator}. Within a window the ISF scale is read from
 * the corrections first, then the carb scale from the meals with that ISF held; every other scale
 * stays at its day-wide value.
 *
 * <p>A scale is kept only when it predicts the window's held-out events better than the day-wide
 * scales do; without such events there is none.</p>
 */
public final class WindowScaleFitter {

    /** Distinct events a window needs before it gets a scale of its own. */
    public static final int MIN_EVENTS = 3;

    /**
     * @param isfScale  multiplier on ISF in this window; null when it cannot be fitted
     * @param isfEvents distinct reliable corrections in this window
     * @param agScale   multiplier on meal magnitude in this window; null when it cannot be fitted
     * @param agEvents  distinct reliable meals in this window
     */
    public record WindowScale(Double isfScale, int isfEvents, Double agScale, int agEvents) {}

    private final RobustFit robustFit;

    public WindowScaleFitter() {
        DigitalTwinCalibrator.Config cfg = new DigitalTwinCalibrator.Config();
        this.robustFit = new RobustFit(new RobustFit.Config(cfg.priorSd, cfg.samplesPerAnchor,
                cfg.huberDelta, cfg.irlsIterations));
    }

    /**
     * @param train   samples to fit from
     * @param val     held-out samples a fitted scale has to prove itself on
     * @param dayWide the twin's scales fitted over the whole day
     * @return an entry for every {@link MealWindow}; a scale is null below {@link #MIN_EVENTS}
     *         events, when its fit rests on a clamp bound or when it fails on {@code val}; the carb
     *         scale is also null when the window's ISF fit was rejected in either way
     */
    public Map<MealWindow, WindowScale> fit(AnchorSampleSource train, AnchorSampleSource val, TwinScales dayWide) {
        List<AnchorSample> samples = train.replay(dayWide);
        List<AnchorSample> heldOut = val.replay(dayWide);
        Map<MealWindow, WindowScale> out = new EnumMap<>(MealWindow.class);
        for (MealWindow window : MealWindow.values()) {
            Predicate<AnchorSample> corrections = drivenBy(window, Regime.CORRECTION);
            int isfEvents = events(samples, corrections);
            DoubleFunction<TwinScales> withIsf =
                    p -> new TwinScales(p, dayWide.agScale(), dayWide.tMaxGScale(), dayWide.egpScale());
            Double isf = isfEvents < MIN_EVENTS ? null : fitScale(train, corrections, withIsf);
            if (isf != null && !(mae(val.replay(withIsf.apply(isf)), corrections) < mae(heldOut, corrections))) {
                isf = null;
            }
            // Enough corrections but no ISF means it was rejected: a meal fit at any other ISF would
            // put the insulin error into the carb scale.
            boolean isfRejected = isfEvents >= MIN_EVENTS && isf == null;

            double heldIsf = isf != null ? isf : dayWide.isfScale();
            Predicate<AnchorSample> meals = drivenBy(window, Regime.MEAL);
            int agEvents = events(samples, meals);
            DoubleFunction<TwinScales> withAg =
                    p -> new TwinScales(heldIsf, p, dayWide.tMaxGScale(), dayWide.egpScale());
            Double ag = agEvents < MIN_EVENTS || isfRejected ? null : fitScale(train, meals, withAg);
            if (ag != null) {
                double own = mae(val.replay(withAg.apply(ag)), meals);
                // Also against the day-wide carbs at the ISF held here: the gain has to be the carb scale's own.
                if (!(own < mae(heldOut, meals) && own < mae(val.replay(withAg.apply(dayWide.agScale())), meals))) {
                    ag = null;
                }
            }

            out.put(window, new WindowScale(isf, isfEvents, ag, agEvents));
        }
        return out;
    }

    private static Predicate<AnchorSample> drivenBy(MealWindow window, Regime regime) {
        return s -> s.eventMs() != null && s.window() == window && s.regime() == regime;
    }

    /** Distinct events: one dose marks many anchors and horizons but is one piece of evidence. */
    private static int events(List<AnchorSample> samples, Predicate<AnchorSample> filter) {
        return (int) samples.stream().filter(filter).map(AnchorSample::eventMs).distinct().count();
    }

    /** NaN without samples, which no comparison passes. */
    private static double mae(List<AnchorSample> samples, Predicate<AnchorSample> filter) {
        return RobustLoss.mae(samples.stream().filter(filter).toList());
    }

    /** The fitted scale, or null when it rests on a clamp bound and so did not converge. */
    private Double fitScale(AnchorSampleSource train, Predicate<AnchorSample> filter,
                            DoubleFunction<TwinScales> toScales) {
        double scale = robustFit.fit(p -> train.replay(toScales.apply(p[0])),
                new double[]{1.0},
                new double[]{TwinScales.MIN_SCALE},
                new double[]{TwinScales.MAX_SCALE},
                filter)[0];
        return DigitalTwinCalibrator.isPinned(scale) ? null : scale;
    }
}
