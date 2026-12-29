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

        WindowScaleFitter.WindowScale breakfast = fitter.fit(source, source, DAY_WIDE).get(MealWindow.BREAKFAST);

        assertThat(breakfast).isEqualTo(new WindowScaleFitter.WindowScale(null, 2, null, 2));
    }

    @Test
    void threeEventsRecoverTheKnownScale() {
        Source source = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 3, 4, 1.2)
                .events(MealWindow.LUNCH, Regime.MEAL, 3, 4, 0.8);

        Map<MealWindow, WindowScaleFitter.WindowScale> fit = fitter.fit(source, source, DAY_WIDE);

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

        WindowScaleFitter.WindowScale dinner = fitter.fit(source, source, DAY_WIDE).get(MealWindow.DINNER);

        assertThat(dinner).isEqualTo(new WindowScaleFitter.WindowScale(null, 1, null, 1));
    }

    @Test
    void scalePinnedAtClampIsNull() {
        Source source = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 4, 8, 3.0)
                .events(MealWindow.BREAKFAST, Regime.MEAL, 4, 8, 0.1);

        WindowScaleFitter.WindowScale breakfast = fitter.fit(source, source, DAY_WIDE).get(MealWindow.BREAKFAST);

        assertThat(breakfast).isEqualTo(new WindowScaleFitter.WindowScale(null, 4, null, 4));
    }

    @Test
    void mealFitHoldsTheWindowsOwnIsfScale() {
        // Meal samples also feel insulin: held at the day-wide ISF, the miss would land in aG.
        Source source = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .mealsWithInsulin(MealWindow.LUNCH, 4, 8, 1.4, 1.0);

        WindowScaleFitter.WindowScale lunch = fitter.fit(source, source, DAY_WIDE).get(MealWindow.LUNCH);

        assertThat(lunch.agScale()).isCloseTo(1.0, within(0.05));
    }

    @Test
    void mealFitStartsFromTheDayWideScalesWithoutAWindowIsf() {
        TwinScales dayWide = new TwinScales(1.4, 1.0, 1.3, 0.8);
        Source source = new Source().mealsWithInsulin(MealWindow.LUNCH, 4, 8, 1.4, 1.0);

        WindowScaleFitter.WindowScale lunch = fitter.fit(source, source, dayWide).get(MealWindow.LUNCH);

        assertThat(lunch.isfScale()).isNull();
        assertThat(lunch.agScale()).isCloseTo(1.0, within(0.05));
        assertThat(source.replayed).allSatisfy(s -> {
            assertThat(s.isfScale()).isEqualTo(1.4);
            assertThat(s.tMaxGScale()).isEqualTo(1.3);
            assertThat(s.egpScale()).isEqualTo(0.8);
        });
    }

    @Test
    void pinnedIsfGivesNoCarbScaleEither() {
        // Held at the day-wide ISF instead, the insulin miss would look like a smaller meal (aG ~0.8).
        Source source = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 4, 8, 2.2)
                .mealsWithInsulin(MealWindow.BREAKFAST, 4, 8, -0.5, 2.2, 1.0);

        WindowScaleFitter.WindowScale breakfast = fitter.fit(source, source, DAY_WIDE).get(MealWindow.BREAKFAST);

        assertThat(breakfast).isEqualTo(new WindowScaleFitter.WindowScale(null, 4, null, 4));
    }

    @Test
    void eachWindowGetsItsOwnScales() {
        Source source = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 3, 4, 1.3)
                .events(MealWindow.BREAKFAST, Regime.MEAL, 3, 4, 1.2)
                .events(MealWindow.DINNER, Regime.CORRECTION, 3, 4, 0.8)
                .events(MealWindow.DINNER, Regime.MEAL, 3, 4, 0.7);

        Map<MealWindow, WindowScaleFitter.WindowScale> fit = fitter.fit(source, source, DAY_WIDE);

        assertThat(fit.get(MealWindow.BREAKFAST).isfScale()).isCloseTo(1.3, within(0.05));
        assertThat(fit.get(MealWindow.BREAKFAST).agScale()).isCloseTo(1.2, within(0.05));
        assertThat(fit.get(MealWindow.DINNER).isfScale()).isCloseTo(0.8, within(0.05));
        assertThat(fit.get(MealWindow.DINNER).agScale()).isCloseTo(0.7, within(0.05));
    }

    @Test
    void aScaleThatMissesTheHeldOutDataIsDropped() {
        Source train = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .events(MealWindow.DINNER, Regime.MEAL, 4, 8, 1.4);
        Source val = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 1, 8, 1.0)
                .events(MealWindow.DINNER, Regime.MEAL, 1, 8, 1.0);

        Map<MealWindow, WindowScaleFitter.WindowScale> fit = fitter.fit(train, val, DAY_WIDE);

        assertThat(fit.get(MealWindow.LUNCH)).isEqualTo(new WindowScaleFitter.WindowScale(null, 4, null, 0));
        assertThat(fit.get(MealWindow.DINNER)).isEqualTo(new WindowScaleFitter.WindowScale(null, 0, null, 4));
    }

    @Test
    void withoutHeldOutSamplesOfTheWindowThereIsNoScale() {
        Source train = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .events(MealWindow.DINNER, Regime.MEAL, 4, 8, 1.4);
        Source otherWindow = new Source()
                .events(MealWindow.BREAKFAST, Regime.CORRECTION, 4, 8, 1.4)
                .events(MealWindow.BREAKFAST, Regime.MEAL, 4, 8, 1.4);

        Map<MealWindow, WindowScaleFitter.WindowScale> fit = fitter.fit(train, otherWindow, DAY_WIDE);

        assertThat(fit.get(MealWindow.LUNCH).isfScale()).isNull();
        assertThat(fit.get(MealWindow.DINNER).agScale()).isNull();
    }

    @Test
    void anIsfScaleTheHeldOutDataRefuseGivesNoCarbScaleEither() {
        Source train = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .events(MealWindow.LUNCH, Regime.MEAL, 4, 8, 1.4);
        Source val = new Source().events(MealWindow.LUNCH, Regime.MEAL, 2, 8, 1.4);

        assertThat(fitter.fit(train, val, DAY_WIDE).get(MealWindow.LUNCH))
                .isEqualTo(new WindowScaleFitter.WindowScale(null, 4, null, 4));
    }

    @Test
    void aCarbScaleCannotPassOnTheMeritOfTheWindowsIsf() {
        // Held out, the meals fit the window's ISF and the day-wide carbs: 1.4 / 1.0, not 1.4 / 1.4.
        Source train = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 4, 8, 1.4)
                .mealsWithInsulin(MealWindow.LUNCH, 4, 8, -6.0, 1.4, 1.4);
        Source val = new Source()
                .events(MealWindow.LUNCH, Regime.CORRECTION, 2, 8, 1.4)
                .mealsWithInsulin(MealWindow.LUNCH, 2, 8, -6.0, 1.4, 1.0);

        WindowScaleFitter.WindowScale lunch = fitter.fit(train, val, DAY_WIDE).get(MealWindow.LUNCH);

        assertThat(lunch.isfScale()).isCloseTo(1.4, within(0.05));
        assertThat(lunch.agScale()).isNull();
    }

    /** Samples whose error is linear in the distance of the scale from its true value. */
    private static final class Source implements AnchorSampleSource {

        private record Point(MealWindow window, Regime regime, long eventMs,
                             double trueIsf, double aIsf, double trueAg, double aAg, double noise) {}

        private final List<Point> points = new ArrayList<>();
        private final List<TwinScales> replayed = new ArrayList<>();
        private final Random rnd = new Random(1L);
        private long nextEvent = 1_000L;

        Source events(MealWindow window, Regime regime, int events, int samplesEach, double truth) {
            boolean correction = regime == Regime.CORRECTION;
            return add(window, regime, events, samplesEach,
                    truth, correction ? -2.5 : 0.0, truth, correction ? 0.0 : 3.0);
        }

        Source mealsWithInsulin(MealWindow window, int events, int samplesEach, double trueIsf, double trueAg) {
            return mealsWithInsulin(window, events, samplesEach, -2.0, trueIsf, trueAg);
        }

        Source mealsWithInsulin(MealWindow window, int events, int samplesEach,
                                double aIsf, double trueIsf, double trueAg) {
            return add(window, Regime.MEAL, events, samplesEach, trueIsf, aIsf, trueAg, 3.0);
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
            replayed.add(s);
            return points.stream()
                    .map(p -> new AnchorSample(60,
                            8.0 + p.aIsf() * (s.isfScale() - p.trueIsf())
                                    + p.aAg() * (s.agScale() - p.trueAg()) + p.noise(),
                            8.0, 8.0, p.regime(), 12, p.window(), p.eventMs()))
                    .toList();
        }
    }
}
