package che.glucosemonitorbe.service;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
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
import che.glucosemonitorbe.hovorka.learning.AnchorSampleSource;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionUncertaintyModel;
import che.glucosemonitorbe.hovorka.learning.ResidualBiasModel;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.service.food.FoodResponseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Switch C in the twin's own nightly run: its replay applies last night's APPLIED food factors to the
 * meals' food shares, on the Gamma kernel they act in. With C off the replay is exactly today's.
 */
class DigitalTwinFoodFactorsTest {

    private static final UUID USER = UUID.randomUUID();
    private static final int READINGS = 250;
    private static final long STEP_MS = 5 * 60_000L;
    private static final Map<String, FoodFactor> LAST_NIGHT = Map.of("7", new FoodFactor(1.0, 1.5));

    private final CgmReadingRepository cgmRepo = mock(CgmReadingRepository.class);
    private final NoteRepository noteRepo = mock(NoteRepository.class);
    private final UserDigitalTwinRepository twinRepo = mock(UserDigitalTwinRepository.class);
    private final FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);
    private final DigitalTwinCalibrator fitter = mock(DigitalTwinCalibrator.class);
    private final FoodResponseService foods = mock(FoodResponseService.class);

    private DigitalTwinCalibrationService calibration;
    private long mealMs;

    @BeforeEach
    void setUp() {
        when(toggles.isDigitalTwinEnabled()).thenReturn(true);
        when(toggles.isGammaAbsorptionEnabled()).thenReturn(true);
        when(toggles.isNutritionAwarePredictionEnabled()).thenReturn(true);
        when(twinRepo.findByUserId(USER)).thenReturn(Optional.empty());
        // The real replay needs a real solver, gut model and basal resolver (the fitter stays mocked).
        DallaManGutModel gut = new DallaManGutModel();
        UserInsulinPreferencesService prefs = mock(UserInsulinPreferencesService.class);
        when(prefs.getRapidIobParameters(USER)).thenReturn(new RapidInsulinIobParameters(4.5, 55.0));
        HovorkaParameterService params = mock(HovorkaParameterService.class);
        double w = HovorkaParameters.DEFAULT_WEIGHT;
        when(params.buildRawForUser(USER)).thenReturn(new HovorkaParameters(
                HovorkaParameters.VG_PER_KG * w, HovorkaParameters.F01_PER_KG * w, HovorkaParameters.F01_PER_KG * w,
                HovorkaParameters.EGP0_PER_KG * w, HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45 / HovorkaParameterService.HALF_LIFE_TO_TMAX_G, 1.0, 2.2, w));
        calibration = new DigitalTwinCalibrationService(cgmRepo, noteRepo, null, twinRepo, null, null,
                params, new HovorkaOdeSolver(gut), gut, new BasalInsulinResolver(),
                prefs, mock(UserSettingsService.class), mock(DigitalTwinService.class), toggles, TwinScaleResets.passing());
        calibration.calibratorFactory = () -> fitter;
        ReflectionTestUtils.setField(calibration, "foodResponseService", foods);
        when(fitter.calibrate(any(), any())).thenReturn(new DigitalTwinCalibrator.Result(TwinScales.neutral(),
                ResidualBiasModel.neutral(), PredictionUncertaintyModel.populationDefault(), 1.0,
                1.0, 100, 25, false, "LOW", "status"));

        // 250 readings 5 min apart ending one step before now (zone UTC: no settings); a meal of food 7.
        long lastMs = Instant.now().toEpochMilli() - STEP_MS;
        long firstMs = lastMs - (READINGS - 1) * STEP_MS;
        List<CgmReading> readings = new ArrayList<>();
        for (int i = 0; i < READINGS; i++) {
            CgmReading r = new CgmReading();
            r.setSgv(110);
            r.setDateTimestamp(firstMs + i * STEP_MS);
            readings.add(r);
        }
        when(cgmRepo.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(readings);
        mealMs = firstMs + 30 * STEP_MS;
        Note meal = new Note();
        meal.setTimestamp(LocalDateTime.ofInstant(Instant.ofEpochMilli(mealMs), ZoneOffset.UTC));
        meal.setCarbs(40.0);
        meal.setInsulin(4.0);
        when(noteRepo.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(foods.sharesOf(meal)).thenReturn(List.of(new FoodShare("7", 40.0)));
        when(foods.appliedFactors(USER)).thenReturn(LAST_NIGHT);
    }

    /** The training engine the fitter received. */
    private PredictionReplayEngine calibrateAndCaptureTrain() {
        calibration.calibrateUser(USER);
        ArgumentCaptor<AnchorSampleSource> train = ArgumentCaptor.forClass(AnchorSampleSource.class);
        verify(fitter).calibrate(train.capture(), any());
        return (PredictionReplayEngine) train.getValue();
    }

    /** A slower person-wide speed moves the replay only on the Gamma kernel. */
    private static boolean runsGamma(PredictionReplayEngine engine) {
        List<AnchorSample> neutral = engine.replay(TwinScales.neutral());
        List<AnchorSample> slower = engine.replay(new TwinScales(1.0, 1.0, 1.5, 1.0));
        assertThat(neutral).isNotEmpty();
        return !neutral.equals(slower);
    }

    @Test
    void twinCalibrationUsesLastNightsFactorsWithSwitchC() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(true);   // switch B stays off
        PredictionReplayEngine train = calibrateAndCaptureTrain();

        List<AnchorSample> configured = train.replayAt(mealMs, TwinScales.neutral());
        assertThat(configured).isNotEmpty();
        // The engine's config carries last night's factors, and the meal carries its food shares.
        assertThat(configured).isEqualTo(train.replayAt(mealMs, TwinScales.neutral(), LAST_NIGHT));
        assertThat(configured).isNotEqualTo(train.replayAt(mealMs, TwinScales.neutral(), Map.of()));
        assertThat(runsGamma(train)).isTrue();   // R17: food factors act only in the Gamma kernel
    }

    @Test
    void switchCOffLeavesTheTwinReplayAsToday() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(false);
        PredictionReplayEngine train = calibrateAndCaptureTrain();

        List<AnchorSample> configured = train.replayAt(mealMs, TwinScales.neutral());
        assertThat(configured).isNotEmpty()
                .isEqualTo(train.replayAt(mealMs, TwinScales.neutral(), Map.of()))
                .isEqualTo(train.replayAt(mealMs, TwinScales.neutral(), LAST_NIGHT));   // no shares on the meal
        assertThat(runsGamma(train)).isFalse();   // switch B off too: Dalla Man, as today
        verifyNoInteractions(foods);
    }

    @Test
    void nutritionAwareOffKeepsFoodFactorsOutOfTheTwin() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(true);
        when(toggles.isNutritionAwarePredictionEnabled()).thenReturn(false);
        PredictionReplayEngine train = calibrateAndCaptureTrain();

        assertThat(train.replayAt(mealMs, TwinScales.neutral()))
                .isEqualTo(train.replayAt(mealMs, TwinScales.neutral(), LAST_NIGHT));
        assertThat(runsGamma(train)).isFalse();
        verifyNoInteractions(foods);
    }
}
