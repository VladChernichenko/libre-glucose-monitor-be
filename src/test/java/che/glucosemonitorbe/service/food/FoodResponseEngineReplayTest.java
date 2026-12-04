package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Event;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.MealReplay;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.sick.SickProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The production meal replay ({@code replayFactory}'s default): the real model on the Gamma kernel,
 * 36 samples at 5…180 min whose count and order do not depend on the food factors, with the twin's
 * scales passed through. The learner's fit relies on all of it.
 */
class FoodResponseEngineReplayTest {

    private static final UUID USER = UUID.randomUUID();
    private static final long STEP_MS = 5 * 60_000L;
    private static final long MEAL_MS = Instant.parse("2026-11-20T12:00:00Z").toEpochMilli();
    private static final Map<String, FoodFactor> PERSONAL = Map.of("7", new FoodFactor(1.5, 1.3));

    private FoodResponseCalibrationService.Window window;
    private FoodResponseCalibrationService service;

    @BeforeEach
    void setUp() {
        // The real replay needs a real solver, gut model and basal resolver.
        DallaManGutModel gut = new DallaManGutModel();
        UserInsulinPreferencesService prefs = mock(UserInsulinPreferencesService.class);
        when(prefs.getRapidIobParameters(USER)).thenReturn(new RapidInsulinIobParameters(4.5, 55.0));
        HovorkaParameterService params = mock(HovorkaParameterService.class);
        double w = HovorkaParameters.DEFAULT_WEIGHT;
        when(params.buildRawForUser(USER)).thenReturn(new HovorkaParameters(
                HovorkaParameters.VG_PER_KG * w, HovorkaParameters.F01_PER_KG * w, HovorkaParameters.F01_PER_KG * w,
                HovorkaParameters.EGP0_PER_KG * w, HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45 / HovorkaParameterService.HALF_LIFE_TO_TMAX_G, 1.0, 2.2, w));
        service = new FoodResponseCalibrationService(null, null, null, null, mock(FoodResponseService.class),
                mock(DigitalTwinService.class), mock(DigitalTwinCalibrationService.class), params,
                new HovorkaOdeSolver(gut), gut, new BasalInsulinResolver(), prefs,
                mock(UserSettingsService.class), mock(FeatureToggleConfig.class),
                mock(PlatformTransactionManager.class));

        // A bolused 40 g meal of food 7, CGM every 5 min from an hour before to 3 h 20 min after it.
        Note meal = new Note();
        meal.setTimestamp(LocalDateTime.ofInstant(Instant.ofEpochMilli(MEAL_MS), ZoneOffset.UTC));
        meal.setCarbs(40.0);
        meal.setInsulin(4.0);
        Event event = DigitalTwinCalibrationService.toEvent(meal, ZoneOffset.UTC)
                .withFoodShares(List.of(new FoodShare("7", 40.0)));
        List<Reading> cgm = new ArrayList<>();
        for (long t = MEAL_MS - 60 * 60_000L; t <= MEAL_MS + 200 * 60_000L; t += STEP_MS) {
            cgm.add(new Reading(t, 6.5));
        }
        window = new FoodResponseCalibrationService.Window(USER, null, ZoneOffset.UTC, SickProfile.EMPTY,
                List.of(meal), List.of(new FoodResponseCalibrationService.Logged(meal, MEAL_MS, event)),
                cgm, MEAL_MS + 300 * 60_000L);
    }

    /** The production replay, built the way {@code calibrateUser} builds it. */
    private MealReplay productionReplay(TwinScales scales) {
        return service.replayFactory.apply(window, scales);
    }

    private static List<Integer> horizons(List<AnchorSample> samples) {
        return samples.stream().map(AnchorSample::horizonMin).toList();
    }

    @Test
    void replaysThirtySixFiniteSamplesFromFiveToOneEightyMinutes() {
        List<AnchorSample> samples = productionReplay(TwinScales.neutral()).replay(MEAL_MS, Map.of());
        assertThat(horizons(samples)).containsExactlyElementsOf(
                IntStream.rangeClosed(1, 36).map(i -> i * 5).boxed().toList());
        assertThat(samples).allSatisfy(s -> {
            assertThat(Double.isFinite(s.predicted())).isTrue();
            assertThat(Double.isFinite(s.actual())).isTrue();
        });
    }

    @Test
    void foodFactorsMovePredictionsButNotTheSamplesTaken() {
        MealReplay replay = productionReplay(TwinScales.neutral());
        List<AnchorSample> catalog = replay.replay(MEAL_MS, Map.of());
        List<AnchorSample> personal = replay.replay(MEAL_MS, PERSONAL);

        assertThat(horizons(personal)).hasSize(36).isEqualTo(horizons(catalog));
        // Food factors act only in the Gamma kernel: a difference shows the replay runs it.
        assertThat(personal.stream().map(AnchorSample::predicted).toList())
                .isNotEqualTo(catalog.stream().map(AnchorSample::predicted).toList());
    }

    @Test
    void twinScalesArePassedThrough() {
        List<AnchorSample> neutral = productionReplay(TwinScales.neutral()).replay(MEAL_MS, Map.of());
        List<AnchorSample> sensitive = productionReplay(TwinScales.of(1.3, 1.0)).replay(MEAL_MS, Map.of());

        assertThat(horizons(sensitive)).isEqualTo(horizons(neutral));
        assertThat(sensitive.stream().map(AnchorSample::predicted).toList())
                .isNotEqualTo(neutral.stream().map(AnchorSample::predicted).toList());
    }
}
