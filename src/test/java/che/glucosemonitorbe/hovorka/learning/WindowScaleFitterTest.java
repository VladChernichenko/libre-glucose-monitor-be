package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.MealWindow;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Per-window scales against synthetic events whose true scales are known. */
class WindowScaleFitterTest {

    private static final TwinScales DAY_WIDE = TwinScales.neutral();

    private final WindowScaleFitter fitter = new WindowScaleFitter();

    @Test
    void twoEventsGiveNoWindowScale() {
        Source source = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 2, 8, 1.2)
                .events(MealWindow.BREAKFAST, Regime.MEAL, 2, 8, 1.2);

        WindowScaleFitter.WindowScale breakfast = fitter.fit(source, DAY_WIDE).get(MealWindow.BREAKFAST);

        assertThat(breakfast).isEqualTo(new WindowScaleFitter.WindowScale(null, 2, null, 2));
    }

    @Test
    void threeEventsRecoverTheKnownScale() {
        Source source = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 3, 4, 1.2)
                .events(MealWindow.LUNCH, Regime.MEAL, 3, 4, 0.8);

        Map<MealWindow, WindowScaleFitter.WindowScale> fit = fitter.fit(source, DAY_WIDE);

        WindowScaleFitter.WindowScale lunch = fit.get(MealWindow.LUNCH);
        assertThat(lunch.isfScale()).isCloseTo(1.2, within(0.05));
        assertThat(lunch.isfEvents()).isEqualTo(3);
        assertThat(lunch.agScale()).isCloseTo(0.8, within(0.05));
        assertThat(lunch.agEvents()).isEqualTo(3);
        assertThat(fit.get(MealWindow.DINNER)).isEqualTo(new WindowScaleFitter.WindowScale(null, 0, null, 0));
    }

    @Test
    void manySamplesOfOneEventCountOnce() {
        Source source = new Source()
                .events(MealWindow.DINNER, Regime.CORRECTION, 1, 40, 1.2)
                .events(MealWindow.DINNER, Regime.MEAL, 1, 40, 1.2);

        WindowScaleFitter.WindowScale dinner = fitter.fit(source, DAY_WIDE).get(MealWindow.DINNER);

        assertThat(dinner).isEqualTo(new WindowScaleFitter.WindowScale(null, 1, null, 1));
    }

    @Test
    void scalePinnedAtClampIsNull() {
        Source source = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 4, 8, 3.0)
                .events(MealWindow.BREAKFAST, Regime.MEAL, 4, 8, 0.1);

        WindowScaleFitter.WindowScale breakfast = fitter.fit(source, DAY_WIDE).get(MealWindow.BREAKFAST);

        assertThat(breakfast).isEqualTo(new WindowScaleFitter.WindowScale(null, 4, null, 4));
    }

    @Test
    void mealFitHoldsTheWindowsOwnIsfScale() {
        // Meal samples also feel insulin: held at the day-wide ISF, the miss would land in aG.
        Source source = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .mealsWithInsulin(MealWindow.LUNCH, 4, 8, 1.4, 1.0);

        WindowScaleFitter.WindowScale lunch = fitter.fit(source, DAY_WIDE).get(MealWindow.LUNCH);

        assertThat(lunch.agScale()).isCloseTo(1.0, within(0.05));
    }

    /** Samples whose error is linear in the distance of the scale from its true value. */
    private static final class Source implements AnchorSampleSource {

        private record Point(MealWindow window, Regime regime, long eventMs,
                             double trueIsf, double aIsf, double trueAg, double aAg, double noise) {}

        private final List<Point> points = new ArrayList<>();
        private final Random rnd = new Random(1L);
        private long nextEvent = 1_000L;

        Source events(MealWindow window, Regime regime, int events, int samplesEach, double truth) {
            boolean correction = regime == Regime.CORRECTION;
            return add(window, regime, events, samplesEach,
                    truth, correction ? -2.5 : 0.0, truth, correction ? 0.0 : 3.0);
        }

        Source mealsWithInsulin(MealWindow window, int events, int samplesEach, double trueIsf, double trueAg) {
            return add(window, Regime.MEAL, events, samplesEach, trueIsf, -2.0, trueAg, 3.0);
        }

        private Source add(MealWindow window, Regime regime, int events, int samplesEach,
                           double trueIsf, double aIsf, double trueAg, double aAg) {
            for (int e = 0; e < events; e++) {
                long eventMs = nextEvent++;
                for (int i = 0; i < samplesEach; i++) {
                    points.add(new Point(window, regime, eventMs,
                            trueIsf, aIsf, trueAg, aAg, 0.1 * rnd.nextGaussian()));
                }
            }
            return this;
        }

        @Override public int anchorCount() { return points.size(); }

        @Override public List<AnchorSample> replay(TwinScales s) {
            return points.stream()
                    .map(p -> new AnchorSample(60,
                            8.0 + p.aIsf() * (s.isfScale() - p.trueIsf())
                                    + p.aAg() * (s.agScale() - p.trueAg()) + p.noise(),
                            8.0, 8.0, p.regime(), 12, p.window(), p.eventMs()))
                    .toList();
        }
    }
}
