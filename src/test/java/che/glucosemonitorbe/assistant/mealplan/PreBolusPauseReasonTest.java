package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.GlucoseCalculationsResponse;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.food.FoodResponseService;
import che.glucosemonitorbe.service.prebolus.PreBolusResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntBinaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The pause reason says what decided the wait: the meal peak, or (switch A) minutes in the tight range;
 * a card without a dose never names a personal curve. London-school: the dashboard forecast is mocked
 * per pause, as in {@link PreBolusPauseOptimizerTest}.
 */
class PreBolusPauseReasonTest {

    private static final UUID USER = UUID.randomUUID();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 31, 13, 0);
    private static final MealMacros FAST_CARBS = new MealMacros(60, 0, 0, 0, 75.0);

    private final GlucoseCalculationsService calculations = mock(GlucoseCalculationsService.class);
    private final PreBolusResolver resolver = mock(PreBolusResolver.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private final UserService users = mock(UserService.class);
    private final FoodResponseService foods = mock(FoodResponseService.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private PreBolusPauseOptimizer optimizer;

    @BeforeEach
    void setUp() {
        optimizer = new PreBolusPauseOptimizer(calculations, resolver, notes, users, new ObjectMapper(), toggles, foods);
        User user = new User();
        user.setUsername("vlad");
        when(users.getUserById(USER)).thenReturn(user);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of());
        when(resolver.resolve(any(), anyList(), any())).thenReturn(Optional.empty());
    }

    /**
     * Each pause's forecast on a 5-minute grid +5..+270 min; {@code glucose} takes (pause, minutes after
     * the meal) and returns tenths of mmol/L. Before the meal the level is 6.0.
     */
    private void forecastByPause(IntBinaryOperator glucose) {
        doAnswer(inv -> {
            GlucoseCalculationsRequest req = inv.getArgument(0);
            int pause = req.getProspectiveNotes().stream()
                    .filter(n -> n.getCarbs() != null && n.getCarbs() > 0)
                    .mapToInt(n -> -n.getMinutesAgo()).findFirst().orElseThrow();
            List<PredictionPointDTO> path = new ArrayList<>();
            for (int m = 5; m <= 270; m += 5) {
                double g = m < pause ? 6.0 : glucose.applyAsInt(pause, m - pause) / 10.0;
                path.add(PredictionPointDTO.builder().timestamp(NOW.plusMinutes(m)).predictedGlucose(g).build());
            }
            return GlucoseCalculationsResponse.builder().predictionPath(path).build();
        }).when(calculations).calculateGlucoseData(any());
    }

    /** A 60-90 min spike that every 5 min of pause lowers by 0.6 mmol/L: 10.0, 9.4, 8.8, 8.2. */
    private void peakFallsWithThePause() {
        forecastByPause((p, after) -> after >= 60 && after < 90 ? 100 - 6 * p / 5 : 60);
    }

    /** The same 8.1 spike for every pause, shorter the longer the pause: 60, 45, 30, 30 min above 7.8. */
    private void timeAboveTightRangeFallsWithThePause() {
        forecastByPause((p, after) -> after >= 60 && after < 60 + Math.max(30, 60 - 3 * p) ? 81 : 60);
    }

    @Test
    void switchAOffKeepsTodaysExactPeakText() {
        peakFallsWithThePause();

        PauseChoice c = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

        assertThat(c.pauseMinutes()).isEqualTo(15);
        assertThat(c.reason()).isEqualTo(
                "Wait 15 min before eating: it lowers the meal peak. Peak about 8.2, back to 6.0 by +4 h.");
    }

    @Test
    void switchAOnNamesThePeakWhenThePeakDecided() {
        toggles.setTightRangeWaitScoringEnabled(true);
        peakFallsWithThePause();

        PauseChoice c = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

        assertThat(c.pauseMinutes()).isEqualTo(15);
        assertThat(c.reason()).isEqualTo(
                "Wait 15 min before eating: it lowers the meal peak. Peak about 8.2, back to 6.0 by +4 h.");
    }

    @Test
    void switchAOnNamesTightRangeMinutesWhenTheyDecided() {
        toggles.setTightRangeWaitScoringEnabled(true);
        timeAboveTightRangeFallsWithThePause();

        PauseChoice c = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

        // Every pause peaks at 8.1 (within 0.5 of each other): the peak cannot have decided the wait.
        assertThat(c.pauseMinutes()).isEqualTo(10);
        assertThat(c.reason()).isEqualTo("Wait 10 min before eating: it keeps glucose in the tight range "
                + "(3.9-7.8 mmol/L) longer. Peak about 8.1, back to 6.0 by +4 h.");
    }

    @Test
    void noDoseCardNeverNamesAPersonalCurve() {   // C8: the 20-min candidate is never scored without a dose
        toggles.setTightRangeWaitScoringEnabled(true);
        toggles.setPersonalFoodResponseEnabled(true);
        when(foods.mainAppliedFood(eq(USER), any())).thenReturn(Optional.of(
                new FoodResponseService.AppliedFood(7L, "buckwheat", 5, null)));
        forecastByPause((p, after) -> 60);

        PauseChoice c = optimizer.choose(USER, NOW, 7.0, 0.0, FAST_CARBS);

        assertThat(c.reason()).isEqualTo("No dose, so no pause.");
        assertThat(c.personalFoodId()).isNull();
        verify(foods, never()).mainAppliedFood(any(), any());
    }
}
