package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.dto.PredictionPointDTO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;

class PauseDecisionTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 12, 0);

    /** Points every 5 min from NOW to NOW+pause+240; the function takes minutes after the meal. */
    private static PauseDecision.Candidate candidate(int pause, IntToDoubleFunction glucoseAtMinuteAfterMeal) {
        List<PredictionPointDTO> pts = new ArrayList<>();
        for (int t = 0; t <= pause + 240; t += 5) {
            pts.add(PredictionPointDTO.builder().timestamp(NOW.plusMinutes(t))
                    .predictedGlucose(glucoseAtMinuteAfterMeal.applyAsDouble(t - pause)).build());
        }
        return new PauseDecision.Candidate(pause, pts, true);
    }

    @Test
    void switchOffKeepsTodaysChoice() {
        var cs = List.of(candidate(0, m -> m >= 40 && m < 60 ? 9.5 : 5.5), candidate(5, m -> m >= 40 && m < 60 ? 9.5 : 5.5),
                candidate(10, m -> 7.5), candidate(15, m -> 7.5));
        assertThat(PauseDecision.decide(cs, NOW, 6.0, false)).isEqualTo(0);
        assertThat(PauseDecision.decide(cs, NOW, 6.0, true)).isEqualTo(10);
    }

    @Test
    void tightRangeGainAloneKeepsLongerWait() {
        var cs = List.of(candidate(0, m -> m >= 60 && m < 120 ? 8.1 : 6.0), candidate(10, m -> m >= 60 && m < 90 ? 7.9 : 6.0));
        assertThat(PauseDecision.decide(cs, NOW, 6.0, true)).isEqualTo(10);
    }

    @Test
    void decisionSaysWhichCriterionKeptTheWait() {
        var tight = List.of(candidate(0, m -> m >= 60 && m < 120 ? 8.1 : 6.0), candidate(10, m -> m >= 60 && m < 90 ? 7.9 : 6.0));
        assertThat(PauseDecision.decision(tight, NOW, 6.0, true)).isEqualTo(new PauseDecision.Decision(10, true));

        var peak = List.of(candidate(0, m -> m >= 60 && m < 90 ? 9.0 : 6.0), candidate(10, m -> m >= 60 && m < 90 ? 8.0 : 6.0));
        assertThat(PauseDecision.decision(peak, NOW, 6.0, true)).isEqualTo(new PauseDecision.Decision(10, false));
        assertThat(PauseDecision.decision(peak, NOW, 6.0, false)).isEqualTo(new PauseDecision.Decision(10, false));
    }

    @Test
    void smallGainBothWaysPrefersShorter() {
        var cs = List.of(candidate(0, m -> m >= 60 && m < 70 ? 8.2 : 6.0), candidate(10, m -> m >= 60 && m < 65 ? 8.0 : 6.0));
        assertThat(PauseDecision.decide(cs, NOW, 6.0, true)).isEqualTo(0);
    }

    @Test
    void exactTieBreaksOnPeakThenShorter() {
        var cs = List.of(candidate(0, m -> m == 60 ? 7.75 : 6.0), candidate(5, m -> m == 60 ? 7.2 : 6.0), candidate(10, m -> m == 60 ? 7.2 : 6.0));
        assertThat(PauseDecision.decide(cs, NOW, 6.0, true)).isEqualTo(5);
    }

    @Test
    void floorStillRejectsUnder4_5() {
        var cs = List.of(candidate(0, m -> 9.0), candidate(10, m -> m == 30 ? 4.4 : 6.0));
        assertThat(PauseDecision.decide(cs, NOW, 6.0, true)).isEqualTo(0);
    }
}
