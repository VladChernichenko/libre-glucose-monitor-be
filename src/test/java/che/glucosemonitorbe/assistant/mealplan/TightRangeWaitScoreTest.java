package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.dto.PredictionPointDTO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;

class TightRangeWaitScoreTest {

    private static final LocalDateTime MEAL = LocalDateTime.of(2026, 12, 3, 12, 0);

    /** Points every 5 min from mealAt-30 to mealAt+240; the function takes minutes since the meal. */
    private static List<PredictionPointDTO> curve(LocalDateTime mealAt, IntToDoubleFunction glucoseAtMinute) {
        List<PredictionPointDTO> points = new ArrayList<>();
        for (int m = -30; m <= 240; m += 5) {
            points.add(PredictionPointDTO.builder()
                    .timestamp(mealAt.plusMinutes(m))
                    .predictedGlucose(glucoseAtMinute.applyAsDouble(m))
                    .build());
        }
        return points;
    }

    @Test
    void flatSixScoresZeroAndAllTight() {
        var c = curve(MEAL, m -> 6.0);
        assertThat(TightRangeWaitScore.score(c, MEAL)).isZero();
        assertThat(TightRangeWaitScore.minutesInTightRange(c, MEAL)).isEqualTo(240.0);
    }

    @Test
    void minuteAbove10CostsMoreThanMinuteBelow10() {
        double above = TightRangeWaitScore.score(curve(MEAL, m -> m >= 60 && m < 90 ? 10.2 : 6.0), MEAL);
        double below = TightRangeWaitScore.score(curve(MEAL, m -> m >= 60 && m < 90 ? 9.9 : 6.0), MEAL);
        assertThat(above).isGreaterThan(below + 30 * 2.0 * 0.9);
    }

    @Test
    void anyHypoMinuteCostsMoreThanAnyHighMinute() {
        double hypo = TightRangeWaitScore.score(curve(MEAL, m -> m >= 60 && m < 65 ? 3.8 : 6.0), MEAL);
        double high = TightRangeWaitScore.score(curve(MEAL, m -> m >= 60 && m < 65 ? 25.0 : 6.0), MEAL);
        assertThat(hypo).isGreaterThan(high);
    }

    @Test
    void ignoresPointsBeforeTheMeal() {
        assertThat(TightRangeWaitScore.score(curve(MEAL, m -> m < 0 ? 14.0 : 6.0), MEAL)).isZero();
    }

    @Test
    void tightRangeIsInclusiveOfBothEdges() {
        assertThat(TightRangeWaitScore.minutesInTightRange(curve(MEAL, m -> 7.8), MEAL)).isEqualTo(240.0);
    }
}
