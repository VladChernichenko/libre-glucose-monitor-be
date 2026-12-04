package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Switch C re-aim of {@link MealPlanService}: the dose is aimed on the food-free forecast. */
class MealPlanServiceReAimTest extends MealPlanServiceTestBase {

    // -- switch C: a food's strength never moves the dose ------------------------------------

    private static final double FOOD_FREE_BASE = 10.6; // food-free landing at 2.0 U
    private static final double PERSONAL_EXTRA = 2.0;  // the personal curve lands this much higher

    private static double foodFreeLanding(double dose) { return FOOD_FREE_BASE - 2.0 * (dose - 2.0); }

    private NutritionSnapshot snapshotWithFoods() {
        return NutritionSnapshot.builder()
                .totalCarbs(40.0).fat(10.0).protein(20.0).fiber(5.0).estimatedGi(60.0)
                .confidence(0.9).patternName("Fast Spike")
                .foodMassBreakdown(List.of(NutritionSnapshot.FoodMassBreakdown.builder()
                        .label("rice").foodId(7L).massG(150.0).carbs(40.0).build()))
                .build();
    }

    /** choose() lands PERSONAL_EXTRA above the food-free landing, as a food factor would make it. */
    private void personalCurveLandsHigher() {
        when(calculator.maxBolusUnits(any())).thenReturn(20.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            double d = inv.getArgument(3);
            return new PauseChoice(0, curveLandingAt(foodFreeLanding(d) + PERSONAL_EXTRA), 9.0, 5.4, "ok");
        });
        when(optimizer.forecastDose(any(), any(), anyDouble(), anyDouble(), any(), anyInt(), eq(false)))
                .thenAnswer(inv -> curveLandingAt(foodFreeLanding(inv.getArgument(3))));
    }

    /** C off, and the pause curve IS the food-free curve: the dose "as if the food factor did not exist". */
    private MealPlan planWithSwitchOff() {
        toggles.setPersonalFoodResponseEnabled(false);
        when(calculator.maxBolusUnits(any())).thenReturn(20.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            double d = inv.getArgument(3);
            return new PauseChoice(0, curveLandingAt(foodFreeLanding(d)), 9.0, 5.4, "ok");
        });
        return service.plan(USER, snapshotWithFoods(), NOW);
    }

    @Test
    void foodStrengthDoesNotMoveTheDose() {
        dose(2.0);
        carbsOnBoard(30.0);
        double honest = planWithSwitchOff().doseUnits();
        reset(optimizer);
        toggles.setPersonalFoodResponseEnabled(true);
        personalCurveLandsHigher();

        MealPlan plan = service.plan(USER, snapshotWithFoods(), NOW);

        assertThat(plan.doseUnits()).isEqualTo(honest);
        // not vacuous: re-aiming from the +2 personal curve would have asked for one more unit
        assertThat(honest).isEqualTo(4.5);
        assertThat(honest + PERSONAL_EXTRA / 2.0).isNotEqualTo(plan.doseUnits());
        verify(optimizer, atLeastOnce()).forecastDose(eq(USER), eq(NOW), eq(8.0), anyDouble(), any(),
                anyInt(), eq(false));
    }

    @Test
    void switchOffReAimsFromThePauseCurveAsToday() {
        dose(2.0);
        carbsOnBoard(30.0);
        assertThat(planWithSwitchOff().doseUnits()).isEqualTo(4.5);
        verify(optimizer, never()).forecastDose(any(), any(), anyDouble(), anyDouble(), any(), anyInt(),
                anyBoolean());
    }

    /**
     * No breakdown for this meal, but buckwheat (APPLIED) eaten 2 h ago: the pause curve carries that past
     * meal's factor and lands higher. The re-aim still reads the food-free forecast, so the dose is the one
     * with no factors at all.
     */
    @Test
    void switchOnWithoutABreakdownStillReAimsFromTheFoodFreeForecast() {
        dose(2.0);
        carbsOnBoard(30.0);
        double noFactors = planWithSwitchOff().doseUnits();
        reset(optimizer);
        toggles.setPersonalFoodResponseEnabled(true);
        personalCurveLandsHigher();   // the +2 is the earlier buckwheat meal's factor in the pause curve

        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(noFactors).isEqualTo(4.5);
        verify(optimizer, atLeastOnce()).forecastDose(eq(USER), eq(NOW), eq(8.0), anyDouble(), any(),
                anyInt(), eq(false));

        reset(optimizer);
        personalCurveLandsHigher();
        NutritionSnapshot emptyFoods = NutritionSnapshot.builder()
                .totalCarbs(40.0).fat(10.0).protein(20.0).fiber(5.0).estimatedGi(60.0).confidence(0.9)
                .patternName("Fast Spike").foodMassBreakdown(List.of()).build();
        assertThat(service.plan(USER, emptyFoods, NOW).doseUnits()).isEqualTo(noFactors);
        verify(optimizer, atLeastOnce()).forecastDose(eq(USER), eq(NOW), eq(8.0), anyDouble(), any(),
                anyInt(), eq(false));
    }
}
