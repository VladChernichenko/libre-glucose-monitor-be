package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.dto.InsulinCalculationResponse;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.GlycemicPatternMatchingService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import org.junit.jupiter.api.BeforeEach;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Shared fixture of {@link MealPlanServiceTest} and {@link MealPlanServiceReAimTest}. */
abstract class MealPlanServiceTestBase {

    static final UUID USER = UUID.randomUUID();
    static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 31, 13, 0);
    static final Instant INSTANT = Instant.parse("2026-10-31T11:00:00Z");

    final CgmFreshnessService freshness = mock(CgmFreshnessService.class);
    final GlucoseCalculationsService calcs = mock(GlucoseCalculationsService.class);
    final InsulinCalculatorService calculator = mock(InsulinCalculatorService.class);
    final PreBolusPauseOptimizer optimizer = mock(PreBolusPauseOptimizer.class);
    final GlycemicPatternMatchingService patterns = mock(GlycemicPatternMatchingService.class);
    final UserSettingsService settings = mock(UserSettingsService.class);
    final HistoryDoseService history = mock(HistoryDoseService.class);
    final CarbsOnBoardService cob = mock(CarbsOnBoardService.class);
    final FeatureToggleConfig toggles = new FeatureToggleConfig();
    MealPlanService service;

    final NutritionSnapshot nutrition = NutritionSnapshot.builder()
            .totalCarbs(40.0).fat(10.0).protein(20.0).fiber(5.0).estimatedGi(60.0)
            .confidence(0.9).patternName("Fast Spike").build();

    @BeforeEach
    void setUp() {
        service = new MealPlanService(freshness, calcs, calculator, optimizer, patterns, settings, history,
                cob, toggles, Clock.fixed(INSTANT, ZoneOffset.UTC));
        UserSettingsDTO s = new UserSettingsDTO();
        s.setTargetGlucoseMmol(5.55);
        s.setAllWindowIsf(2.0);
        s.setCsfFromRatio(MealWindow.LUNCH, 10.0);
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
        trust(true, true);
    }

    void trust(boolean shown, boolean upTo4h) {
        when(calcs.forecastTrust(eq(USER), eq(NOW), anyDouble()))
                .thenReturn(new GlucoseCalculationsService.ForecastTrust(shown, upTo4h));
    }

    static CgmReadingDTO reading(double mmol) {
        return new CgmReadingDTO(mmol, NOW, 3, "Flat");
    }

    void dose(double units) {
        when(calculator.calculateRecommendedInsulin(any()))
                .thenReturn(InsulinCalculationResponse.builder().recommendedInsulin(units).build());
    }

    /** A curve from NOW to +240 min whose last point (the 4 h landing) is {@code landing}. */
    static List<PredictionPointDTO> curveLandingAt(double landing) {
        return List.of(PredictionPointDTO.builder().timestamp(NOW.plusMinutes(5)).predictedGlucose(8.0).build(),
                PredictionPointDTO.builder().timestamp(NOW.plusMinutes(240)).predictedGlucose(landing).build());
    }

    void carbsOnBoard(double grams) {
        when(cob.calculateTotalCarbsOnBoard(any(), eq(NOW), any(UserSettingsDTO.class))).thenReturn(grams);
    }
}
