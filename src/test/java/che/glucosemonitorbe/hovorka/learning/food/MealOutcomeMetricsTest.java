package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;

class MealOutcomeMetricsTest {

    private static final long T = 1_800_000_000_000L;

    /** Readings every 5 min over 0..240 min with the value given per minute. */
    private static List<Reading> series(IntToDoubleFunction mmolAtMinute) {
        List<Reading> out = new ArrayList<>();
        for (int m = 0; m <= 240; m += 5) out.add(new Reading(T + m * 60_000L, mmolAtMinute.applyAsDouble(m)));
        return out;
    }

    @Test
    void flatSixIsAllTight() {
        var o = MealOutcomeMetrics.of(T, series(m -> 6.0));
        assertThat(o.minutesTight()).isEqualTo(240);
        assertThat(o.minutesInRange()).isEqualTo(240);
        assertThat(o.minutesUnder()).isZero();
        assertThat(o.coverage()).isEqualTo(1.0);
    }

    @Test
    void countsHighAndLowMinutes() {
        // 0-59: 9.0 (in range, not tight), 60-119: 12.0 (high), 120-179: 3.0 (under), 180-239: 6.0 (tight)
        var o = MealOutcomeMetrics.of(T, series(m -> m < 60 ? 9.0 : m < 120 ? 12.0 : m < 180 ? 3.0 : 6.0));
        assertThat(o.minutesUnder()).isBetween(55, 65);
        assertThat(o.minutesTight()).isBetween(55, 65);
        assertThat(o.minutesInRange()).isBetween(115, 125);
        assertThat(o.peak0to120()).isGreaterThan(11.0);
    }

    @Test
    void gapsOver20MinutesAreNotCounted() {
        List<Reading> r = new ArrayList<>();
        for (int m = 0; m <= 60; m += 5) r.add(new Reading(T + m * 60_000L, 6.0));
        for (int m = 120; m <= 240; m += 5) r.add(new Reading(T + m * 60_000L, 6.0));   // 60 min hole
        var o = MealOutcomeMetrics.of(T, r);
        assertThat(o.minutesTight()).isBetween(177, 182);
        assertThat(o.coverage()).isBetween(0.73, 0.76);
    }

    @Test
    void peakOnlyLooksAtFirstTwoHours() {
        var o = MealOutcomeMetrics.of(T, series(m -> m == 60 ? 9.0 : m == 180 ? 14.0 : 6.0));
        assertThat(o.peak0to120()).isEqualTo(9.0);
    }

    @Test
    void noCountedStepInTheFirstTwoHoursMeansNoPeak() {   // C13: CGM only from +125 min, never a fake 0 peak
        List<Reading> r = new ArrayList<>();
        for (int m = 125; m <= 240; m += 5) r.add(new Reading(T + m * 60_000L, 6.0));
        var o = MealOutcomeMetrics.of(T, r);
        assertThat(o.countedMinutes()).isPositive();
        assertThat(o.peak0to120()).isNaN();
        assertThat(o.hasPeak()).isFalse();
        assertThat(MealOutcomeMetrics.of(T, series(m -> 6.0)).hasPeak()).isTrue();
    }

    @Test
    void noReadingsMeansNothingCounted() {
        var o = MealOutcomeMetrics.of(T, List.of());
        assertThat(o.coverage()).isZero();
        assertThat(o.countedMinutes()).isZero();
    }
}
