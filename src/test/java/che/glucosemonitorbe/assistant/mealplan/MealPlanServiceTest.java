package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.dto.InsulinCalculationRequest;
import che.glucosemonitorbe.dto.InsulinCalculationResponse;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.exception.DosingRefusalReason;
import che.glucosemonitorbe.exception.DosingRefusedException;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.GlycemicPatternMatchingService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import che.glucosemonitorbe.dto.PredictionPointDTO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class MealPlanServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 31, 13, 0);
    private static final Instant INSTANT = Instant.parse("2026-10-31T11:00:00Z");

    private final CgmFreshnessService freshness = mock(CgmFreshnessService.class);
    private final GlucoseCalculationsService calcs = mock(GlucoseCalculationsService.class);
    private final InsulinCalculatorService calculator = mock(InsulinCalculatorService.class);
    private final PreBolusPauseOptimizer optimizer = mock(PreBolusPauseOptimizer.class);
    private final GlycemicPatternMatchingService patterns = mock(GlycemicPatternMatchingService.class);
    private final UserSettingsService settings = mock(UserSettingsService.class);
    private final HistoryDoseService history = mock(HistoryDoseService.class);
    private final CarbsOnBoardService cob = mock(CarbsOnBoardService.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private MealPlanService service;

    private final NutritionSnapshot nutrition = NutritionSnapshot.builder()
            .totalCarbs(40.0).fat(10.0).protein(20.0).fiber(5.0).estimatedGi(60.0)
            .confidence(0.9).patternName("Fast Spike").build();

    @BeforeEach
    void setUp() {
        service = new MealPlanService(freshness, calcs, calculator, optimizer, patterns, settings, history,
                cob, toggles, Clock.fixed(INSTANT, ZoneOffset.UTC));
        UserSettingsDTO s = new UserSettingsDTO();
        s.setTargetGlucoseMmol(5.55);
        s.setIsf(2.0);
        s.setGramsPerUnitLunch(10.0);
        when(settings.getUserSettings(USER)).thenReturn(s);
        GlucoseCalculationsService.ActiveCobIobInputs inputs = new GlucoseCalculationsService.ActiveCobIobInputs(
                List.of(), List.of(), List.<InsulinDose>of(), s, new RapidInsulinIobParameters(4.0, 75));
        when(calcs.activeCobIobInputs(USER, NOW)).thenReturn(inputs);
        when(calculator.calculateTotalActiveInsulin(any(), eq(NOW), eq(4.0), eq(75.0))).thenReturn(1.234);
        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.of(reading(8.0)));
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any()))
                .thenReturn(new PauseChoice(10, List.of(), 9.0, 5.0, "ok"));
        when(history.evaluate(any(), any(), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenReturn(Optional.empty());
    }

    private static CgmReadingDTO reading(double mmol) {
        return new CgmReadingDTO(mmol, NOW, 3, "Flat");
    }

    private void dose(double units) {
        when(calculator.calculateRecommendedInsulin(any()))
                .thenReturn(InsulinCalculationResponse.builder().recommendedInsulin(units).build());
    }

    @Test
    void rangeFromConfidence() {
        assertThat(NutritionRange.of(40, 0.9).low()).isCloseTo(36, within(1e-9));
        assertThat(NutritionRange.of(40, 0.9).high()).isCloseTo(44, within(1e-9));
        assertThat(NutritionRange.of(40, 0.2).low()).isCloseTo(24, within(1e-9));
        assertThat(NutritionRange.of(40, 0.2).high()).isCloseTo(56, within(1e-9));
        assertThat(NutritionRange.of(40, null).low()).isCloseTo(24, within(1e-9));
        assertThat(NutritionRange.of(40, null).high()).isCloseTo(56, within(1e-9));
        assertThat(NutritionRange.of(40, 0.9).mid()).isEqualTo(40);
    }

    @Test
    void doseFromCalculatorWithTargetSetting() {
        dose(3.0);
        MealPlan plan = service.plan(USER, nutrition, NOW);

        ArgumentCaptor<InsulinCalculationRequest> req = ArgumentCaptor.forClass(InsulinCalculationRequest.class);
        verify(calculator).calculateRecommendedInsulin(req.capture());
        assertThat(req.getValue().getTargetGlucose()).isEqualTo(5.55);
        assertThat(req.getValue().getActiveInsulin()).isEqualTo(1.23);
        assertThat(req.getValue().getCurrentGlucose()).isEqualTo(8.0);
        // 40 g carbs + the forecast's protein rise: 20 g × 0.5 glucogenic × 0.4 g/g = 4 g.
        assertThat(req.getValue().getCarbs()).isCloseTo(44.0, within(1e-9));
        assertThat(req.getValue().getClientTimeInfo().toLocalDateTime()).isEqualTo(NOW);
        assertThat(plan.doseUnits()).isEqualTo(3.0);
        assertThat(plan.pause().pauseMinutes()).isEqualTo(10);
        assertThat(plan.patternLabel()).isEqualTo("Fast Spike");
        assertThat(plan.stale()).isFalse();
        assertThat(plan.carbs().low()).isCloseTo(36, within(1e-9));
    }

    /** 2026-11-26: chicken, egg, beet - 9.5 g carbs, 39.4 g protein; the dose covered only the carbs. */
    @Test
    void highProteinMealIsDosedForTheForecastsProteinRise() {
        dose(1.5);
        service.plan(USER, NutritionSnapshot.builder().totalCarbs(9.5).fat(11.8).protein(39.4).fiber(2.1)
                .estimatedGi(42.3).confidence(0.9).patternName("Flat Plateau").build(), NOW);

        ArgumentCaptor<InsulinCalculationRequest> req = ArgumentCaptor.forClass(InsulinCalculationRequest.class);
        verify(calculator).calculateRecommendedInsulin(req.capture());
        assertThat(req.getValue().getCarbs()).isCloseTo(9.5 + 7.88, within(1e-9));
    }

    @Test
    void proteinEquivalentMatchesTheForecastsThresholds() {
        assertThat(MealPlanService.proteinCarbEquivalent(0, 60)).isZero();   // no carbs: forecast has no meal
        assertThat(MealPlanService.proteinCarbEquivalent(30, 9)).isZero();   // 1.8 g < 2 g minimum
        assertThat(MealPlanService.proteinCarbEquivalent(30, 10)).isCloseTo(2.0, within(1e-9));
    }

    @Test
    void doseWhoseForecastGoesBelowHypoIsWithheld() {
        // Real case: 7.7 U on board, the calculator still asked for 4.5 U; its forecast bottomed at 1.0.
        dose(4.5);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any()))
                .thenReturn(new PauseChoice(null, List.of(), 8.2, 1.0, "pre-bolus in flight", true));

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.doseUnits()).isNull();
        assertThat(plan.refusalCode()).isEqualTo("FORECAST_LOW");
        assertThat(plan.pause().min()).isEqualTo(1.0); // kept so the card and reply can say how low
        assertThat(plan.history()).isNull();
        verifyNoInteractions(history);
    }

    @Test
    void doseWhoseForecastStaysAtHypoLineIsKept() {
        dose(2.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any()))
                .thenReturn(new PauseChoice(0, List.of(), 9.0, 3.9, "ok"));

        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(2.0);
    }

    /** A curve from NOW to +240 min whose last point (the 4 h landing) is {@code landing}. */
    private static List<PredictionPointDTO> curveLandingAt(double landing) {
        return List.of(PredictionPointDTO.builder().timestamp(NOW.plusMinutes(5)).predictedGlucose(8.0).build(),
                PredictionPointDTO.builder().timestamp(NOW.plusMinutes(240)).predictedGlucose(landing).build());
    }

    /** Forecast landing falls 2.0 mmol/L per unit (the settings' ISF) from 10.6 at 2.0 U. */
    private void landingFallsWithDose() {
        when(calculator.maxBolusUnits(any())).thenReturn(20.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            double d = inv.getArgument(3);
            return new PauseChoice(0, curveLandingAt(10.6 - 2.0 * (d - 2.0)), 9.0, 5.4, "ok");
        });
    }

    private void carbsOnBoard(double grams) {
        when(cob.calculateTotalCarbsOnBoard(any(), eq(NOW), any(UserSettingsDTO.class))).thenReturn(grams);
    }

    /** 2026-11-27: the calculator's 2 U left the card's forecast at 10.6 at +4 h; the goal is always target. */
    @Test
    void doseIsAimedAtLandingOnTarget() {
        dose(2.0);
        landingFallsWithDose();
        carbsOnBoard(30.0); // room for 3 U more at 10 g/U

        MealPlan plan = service.plan(USER, nutrition, NOW);

        // 2 + (10.6 - 5.55) / 2 = 4.525 -> 4.5 U (rounded down), which lands at 5.6.
        assertThat(plan.doseUnits()).isEqualTo(4.5);
        assertThat(plan.pause().curve().get(1).getPredictedGlucose()).isCloseTo(5.6, within(1e-9));
        verify(optimizer).choose(USER, NOW, 8.0, 4.5, new MealMacros(40, 10, 20, 5, 60.0));
    }

    @Test
    void optimizerGetsTheMealsFoods() {
        dose(3.0);
        carbsOnBoard(30.0);
        NutritionSnapshot withFoods = NutritionSnapshot.builder()
                .totalCarbs(40.0).fat(10.0).protein(20.0).fiber(5.0).estimatedGi(60.0)
                .confidence(0.9).patternName("Fast Spike")
                .foodMassBreakdown(List.of(
                        NutritionSnapshot.FoodMassBreakdown.builder().label("buckwheat").foodId(7L).build(),
                        NutritionSnapshot.FoodMassBreakdown.builder().label("milk").build()))
                .build();

        service.plan(USER, withFoods, NOW);

        verify(optimizer).choose(eq(USER), eq(NOW), anyDouble(), anyDouble(),
                argThat(m -> m.foods() != null && m.foods().size() == 2 && m.foods().get(0).getFoodId() == 7L));
    }

    /**
     * 2026-11-29 salad: the calculator's 4 U (6.1 U on board, 23 g COB) was re-aimed to 11 U because the
     * forecast carried the absorbing meal twice. A raise may only cover the carbs on board at the
     * window's ratio: 4 + 23 / 10 = 6.3 -> 6.0 U.
     */
    @Test
    void raiseIsCappedAtTheCarbsOnBoard() {
        dose(4.0);
        when(calculator.maxBolusUnits(any())).thenReturn(20.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            double d = inv.getArgument(3);
            return new PauseChoice(10, curveLandingAt(15.9 - 1.4 * (d - 4.0)), 15.2, 6.2, "ok");
        });
        carbsOnBoard(23.0);

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.doseUnits()).isEqualTo(6.0);
        verify(optimizer, never()).choose(any(), any(), anyDouble(), doubleThat(d -> d > 6.0), any());
    }

    @Test
    void noCarbsOnBoardMeansNoRaise() {
        dose(2.0);
        landingFallsWithDose();
        carbsOnBoard(0.0);

        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(2.0);
    }

    @Test
    void noRatioForTheWindowMeansNoRaise() {
        dose(2.0);
        landingFallsWithDose();
        carbsOnBoard(30.0);
        settings.getUserSettings(USER).setGramsPerUnitLunch(null);

        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(2.0);
    }

    @Test
    void doseIsReducedWhenTheForecastLandsBelowTarget() {
        dose(4.0);
        when(calculator.maxBolusUnits(any())).thenReturn(20.0);
        when(optimizer.choose(any(), any(), anyDouble(), anyDouble(), any())).thenAnswer(inv -> {
            double d = inv.getArgument(3);
            return new PauseChoice(0, curveLandingAt(4.55 - 2.0 * (d - 4.0)), 9.0, 4.6, "ok");
        });

        // 4 + (4.55 - 5.55) / 2 = 3.5 U, landing 5.55.
        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(3.5);
    }

    @Test
    void aLandingDoseAboveMaxBolusIsRefused() {
        dose(2.0);
        landingFallsWithDose();
        carbsOnBoard(30.0);
        when(calculator.maxBolusUnits(any())).thenReturn(3.0);

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.doseUnits()).isNull();
        assertThat(plan.refusalCode()).isEqualTo(DosingRefusalReason.DOSE_EXCEEDS_MAX_BOLUS.name());
    }

    @Test
    void refusalSurfaced() {
        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.of(reading(3.7)));
        when(calculator.calculateRecommendedInsulin(any()))
                .thenThrow(new DosingRefusedException(DosingRefusalReason.GLUCOSE_BELOW_SAFE_THRESHOLD, "low"));

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.refusalCode()).isEqualTo("GLUCOSE_BELOW_SAFE_THRESHOLD");
        assertThat(plan.doseUnits()).isNull();
        assertThat(plan.pause()).isNull();
        assertThat(plan.stale()).isFalse();
        verifyNoInteractions(optimizer);
    }

    @Test
    void staleReadingGivesNutritionOnly() {
        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.empty());

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.stale()).isTrue();
        assertThat(plan.doseUnits()).isNull();
        assertThat(plan.refusalCode()).isNull();
        assertThat(plan.pause()).isNull();
        assertThat(plan.carbs().mid()).isEqualTo(40.0);
        verifyNoInteractions(calculator, optimizer);
    }

    @Test
    void doseRoundedTo0_5() {
        dose(3.49);
        MealPlan plan = service.plan(USER, nutrition, NOW);
        assertThat(plan.doseUnits()).isEqualTo(3.0);
        verify(optimizer).choose(eq(USER), eq(NOW), eq(8.0), eq(3.0), any());

        dose(3.5);
        assertThat(service.plan(USER, nutrition, NOW).doseUnits()).isEqualTo(3.5);
    }

    @Test
    void negativeCarbsRefusedWithoutCalculator() {
        nutrition.setTotalCarbs(-10.0);
        MealPlan plan = service.plan(USER, nutrition, NOW);
        assertThat(plan.refusalCode()).isEqualTo("INVALID_INPUT");
        assertThat(plan.doseUnits()).isNull();
        assertThat(plan.pause()).isNull();
        verifyNoInteractions(calculator, optimizer);
    }

    @Test
    void nanConfidenceTreatedAsNull() {
        nutrition.setConfidence(Double.NaN);
        dose(3.0);
        assertThat(service.plan(USER, nutrition, NOW).carbs().low()).isCloseTo(24, within(1e-9));
        nutrition.setConfidence(1.5);
        assertThat(service.plan(USER, nutrition, NOW).carbs().high()).isCloseTo(56, within(1e-9));
    }

    @Test
    void zeroDoseIsNotARefusal() {
        dose(0.4);
        MealPlan plan = service.plan(USER, nutrition, NOW);
        assertThat(plan.doseUnits()).isEqualTo(0.0);
        assertThat(plan.refusalCode()).isNull();
        verify(optimizer).choose(eq(USER), eq(NOW), eq(8.0), eq(0.0), any());
    }

    @Test
    void borrowedGiFoodsArePassedToThePlan() {
        dose(3.0);
        nutrition.setGiBorrowedFoods(List.of("teff \u2190 millet"));

        assertThat(service.plan(USER, nutrition, NOW).giBorrowedFoods()).containsExactly("teff \u2190 millet");

        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.empty());
        assertThat(service.plan(USER, nutrition, NOW).giBorrowedFoods()).containsExactly("teff \u2190 millet");
    }

    @Test
    void planWithoutBorrowedGiHasAnEmptyList() {
        dose(3.0);
        nutrition.setGiBorrowedFoods(null);

        assertThat(service.plan(USER, nutrition, NOW).giBorrowedFoods()).isEmpty();
    }

    @Test
    void historyDoseAttachedWithTheCalculatorsOwnTerms() {
        dose(3.0);
        nutrition.setFoodMassBreakdown(List.of(
                NutritionSnapshot.FoodMassBreakdown.builder().label("soup").build(),
                NutritionSnapshot.FoodMassBreakdown.builder().label("bread").build()));
        HistoryDose hd = new HistoryDose(4.0, 3.0, 33.3, List.of(UUID.randomUUID()), null);
        when(history.evaluate(any(), any(), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenReturn(Optional.of(hd));

        MealPlan plan = service.plan(USER, nutrition, NOW);

        assertThat(plan.history()).isSameAs(hd);
        ArgumentCaptor<che.glucosemonitorbe.assistant.episode.Situation> sit =
                ArgumentCaptor.forClass(che.glucosemonitorbe.assistant.episode.Situation.class);
        // correction = (8.0 - 5.55) / ISF 2.0 = 1.225; IOB = the 1.23 U the calculator was given;
        // model dose = the plan's rounded 3.0 U; carbs = 40 g.
        verify(history).evaluate(eq(USER), sit.capture(), eq(3.0), doubleThat(c -> Math.abs(c - 1.225) < 1e-9),
                eq(1.23), eq(40.0));
        assertThat(sit.getValue().foodText()).isEqualTo("soup, bread");
        assertThat(sit.getValue().minuteOfDay()).isEqualTo(13 * 60);
        assertThat(sit.getValue().glucose()).isEqualTo(8.0);
        assertThat(sit.getValue().iob()).isEqualTo(1.23);
        assertThat(sit.getValue().activityMinutes()).isZero();
        assertThat(sit.getValue().macros()).isEqualTo(new MealMacros(40, 10, 20, 5, 60.0));
    }

    @Test
    void historyFoodTextFallsBackToPatternName() {
        dose(3.0);
        service.plan(USER, nutrition, NOW);
        ArgumentCaptor<che.glucosemonitorbe.assistant.episode.Situation> sit =
                ArgumentCaptor.forClass(che.glucosemonitorbe.assistant.episode.Situation.class);
        verify(history).evaluate(eq(USER), sit.capture(), anyDouble(), anyDouble(), anyDouble(), anyDouble());
        assertThat(sit.getValue().foodText()).isEqualTo("Fast Spike");
    }

    @Test
    void historyNotEvaluatedWithoutADose() {
        dose(0.4); // rounds to 0.0
        assertThat(service.plan(USER, nutrition, NOW).history()).isNull();

        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.empty());
        assertThat(service.plan(USER, nutrition, NOW).history()).isNull();

        when(freshness.freshReading(USER, INSTANT)).thenReturn(Optional.of(reading(3.7)));
        when(calculator.calculateRecommendedInsulin(any()))
                .thenThrow(new DosingRefusedException(DosingRefusalReason.GLUCOSE_BELOW_SAFE_THRESHOLD, "low"));
        assertThat(service.plan(USER, nutrition, NOW).history()).isNull();

        verifyNoInteractions(history);
    }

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
