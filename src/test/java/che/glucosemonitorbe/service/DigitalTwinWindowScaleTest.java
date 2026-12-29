package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.TwinScaleReset;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.AnchorSampleSource;
import che.glucosemonitorbe.hovorka.learning.CurveScale;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionUncertaintyModel;
import che.glucosemonitorbe.hovorka.learning.ResidualBiasModel;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.WindowScaleFitter;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserInsulinCurveRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The nightly run stores the per-window scales of an applied twin, behind the proposals flag. */
class DigitalTwinWindowScaleTest {

    private static final UUID USER = UUID.randomUUID();
    private static final long STEP_MS = 5 * 60_000L;
    private static final int READINGS = 600;
    private static final TwinScales DAY_WIDE = new TwinScales(1.2, 0.9, 1.0, 1.0);

    private final UserDigitalTwinRepository twinRepo = mock(UserDigitalTwinRepository.class);
    private final TwinWindowScaleRepository windowRepo = mock(TwinWindowScaleRepository.class);
    private final WindowScaleFitter windowFitter = mock(WindowScaleFitter.class);
    private final DigitalTwinCalibrator fitter = mock(DigitalTwinCalibrator.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();

    private final UserInsulinCurveRepository curveRepo = mock(UserInsulinCurveRepository.class);
    private TwinScaleReset reset = TwinScaleResets.passing();

    @BeforeEach
    void flagsOn() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
        when(twinRepo.findByUserId(USER)).thenReturn(Optional.empty());
        when(windowFitter.fit(any(), any(), any())).thenReturn(Map.of(
                MealWindow.BREAKFAST, new WindowScaleFitter.WindowScale(1.3, 4, null, 1)));
    }

    @Test
    void calibrationStoresWindowScales() {
        calibrate(true);

        ArgumentCaptor<AnchorSampleSource> train = ArgumentCaptor.forClass(AnchorSampleSource.class);
        ArgumentCaptor<AnchorSampleSource> fitted = ArgumentCaptor.forClass(AnchorSampleSource.class);
        ArgumentCaptor<AnchorSampleSource> val = ArgumentCaptor.forClass(AnchorSampleSource.class);
        ArgumentCaptor<AnchorSampleSource> heldOut = ArgumentCaptor.forClass(AnchorSampleSource.class);
        verify(fitter).calibrate(train.capture(), val.capture());
        verify(windowFitter).fit(fitted.capture(), heldOut.capture(), eq(DAY_WIDE));
        assertThat(fitted.getValue()).isSameAs(train.getValue());
        assertThat(heldOut.getValue()).isSameAs(val.getValue());

        assertThat(storedRows())
                .extracting(TwinWindowScale::getUserId, TwinWindowScale::getMealWindow, TwinWindowScale::getIsfScale,
                        TwinWindowScale::getIsfEvents, TwinWindowScale::getAgScale, TwinWindowScale::getAgEvents)
                .containsExactly(tuple(USER, MealWindow.BREAKFAST, 1.3, 4, null, 1));
        assertThat(storedRows()).allSatisfy(r -> assertThat(r.getFittedAt()).isNotNull());
    }

    @Test
    void unappliedTwinStoresNone() {
        calibrate(false);

        verifyNoInteractions(windowFitter);
        // rows of an earlier applied fit are dropped with it
        assertThat(storedRows()).isEmpty();
    }

    @Test
    void flagOffStoresNone() {
        toggles.setTwinProposalsEnabled(false);
        calibrate(true);

        verifyNoInteractions(windowFitter, windowRepo);
    }

    @Test
    void failedWindowFitKeepsTheDayWideCalibration() {
        when(windowFitter.fit(any(), any(), any())).thenThrow(new IllegalStateException("boom"));

        assertThat(calibrate(true)).isNotNull();

        ArgumentCaptor<UserDigitalTwin> twin = ArgumentCaptor.forClass(UserDigitalTwin.class);
        verify(twinRepo).save(twin.capture());
        assertThat(twin.getValue().getIsfScale()).isEqualTo(1.2);
        assertThat(twin.getValue().getApplied()).isTrue();
        assertThat(storedRows()).isEmpty();
    }

    @Test
    void aFitOvertakenByACoefficientChangeWritesNothing() {
        TwinScaleReset reset = mock(TwinScaleReset.class); // refuses: writeIfCurrent returns false
        this.reset = reset;

        calibrate(true);

        verify(reset).writeIfCurrent(eq(USER), any(), any());
        verify(twinRepo, never()).save(any());
        verifyNoInteractions(windowRepo);
    }

    @Test
    void failedCurveFitKeepsTheTwin() {
        toggles.setTwinProposalsEnabled(false);
        toggles.setPersonalInsulinCurveEnabled(true);
        when(fitter.fitInsulinCurve(any(), any(), any(), any(), anyInt())).thenThrow(new IllegalStateException("boom"));

        assertThat(calibrate(true)).isNotNull();

        verify(twinRepo).save(any());
        verify(curveRepo, never()).save(any());
    }

    @Test
    void failedCurveSaveKeepsTheTwin() {
        toggles.setPersonalInsulinCurveEnabled(true);
        when(fitter.fitInsulinCurve(any(), any(), any(), any(), anyInt()))
                .thenReturn(new DigitalTwinCalibrator.CurveFit(CurveScale.NEUTRAL, false, 1.0, 1.0, 0, "status"));
        when(curveRepo.save(any())).thenThrow(new IllegalStateException("boom"));

        assertThat(calibrate(true)).isNotNull();

        verify(curveRepo).save(any());
        verify(twinRepo).save(any());
        // its own transaction, so that it cannot roll the twin back
        verify(reset, times(2)).writeIfCurrent(eq(USER), any(), any());
    }

    @SuppressWarnings("unchecked")
    private List<TwinWindowScale> storedRows() {
        ArgumentCaptor<List<TwinWindowScale>> rows = ArgumentCaptor.forClass(List.class);
        verify(windowRepo).replace(eq(USER), rows.capture());
        return rows.getValue();
    }

    private DigitalTwinCalibrator.Result calibrate(boolean applied) {
        CgmReadingRepository cgmRepo = mock(CgmReadingRepository.class);
        UserInsulinPreferencesService insulinPrefs = mock(UserInsulinPreferencesService.class);
        HovorkaParameterService params = mock(HovorkaParameterService.class);
        double w = HovorkaParameters.DEFAULT_WEIGHT;
        when(params.buildRawForUser(USER)).thenReturn(new HovorkaParameters(
                HovorkaParameters.VG_PER_KG * w, HovorkaParameters.F01_PER_KG * w, HovorkaParameters.F01_PER_KG * w,
                HovorkaParameters.EGP0_PER_KG * w, HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45 / HovorkaParameterService.HALF_LIFE_TO_TMAX_G, 1.0, 2.2, w));
        when(insulinPrefs.getRapidIobParameters(USER)).thenReturn(new RapidInsulinIobParameters(4.5, 75.0));
        long firstMs = Instant.now().toEpochMilli() - READINGS * STEP_MS;
        List<CgmReading> readings = new ArrayList<>();
        for (int i = 0; i < READINGS; i++) {
            CgmReading r = new CgmReading();
            r.setSgv(200);
            r.setDateTimestamp(firstMs + i * STEP_MS);
            readings.add(r);
        }
        when(insulinPrefs.currentRapidCode(USER)).thenReturn("RAPID");
        when(insulinPrefs.getCatalogRapidIobParameters(USER)).thenReturn(new RapidInsulinIobParameters(4.5, 75.0));
        when(cgmRepo.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(readings);
        when(fitter.calibrate(any(), any())).thenReturn(new DigitalTwinCalibrator.Result(DAY_WIDE,
                ResidualBiasModel.neutral(), PredictionUncertaintyModel.populationDefault(), 1.0,
                0.8, 100, 25, applied, "LOW", "status"));

        DallaManGutModel gut = new DallaManGutModel();
        DigitalTwinCalibrationService calibration = new DigitalTwinCalibrationService(cgmRepo,
                mock(NoteRepository.class), null, twinRepo, curveRepo, null, params, new HovorkaOdeSolver(gut), gut,
                new BasalInsulinResolver(), insulinPrefs, mock(UserSettingsService.class),
                mock(DigitalTwinService.class), toggles, reset);
        calibration.calibratorFactory = () -> fitter;
        calibration.windowScaleFitter = windowFitter;
        calibration.windowScaleRepository = windowRepo;
        return calibration.calibrateUser(USER);
    }
}
