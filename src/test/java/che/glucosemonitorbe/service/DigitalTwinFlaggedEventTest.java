package che.glucosemonitorbe.service;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.AnchorSampleSource;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionUncertaintyModel;
import che.glucosemonitorbe.hovorka.learning.ResidualBiasModel;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.GlycemicEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A flagged window carries no reliable event, even when too little data is left to exclude it. */
class DigitalTwinFlaggedEventTest {

    private static final UUID USER = UUID.randomUUID();
    private static final long STEP_MS = 5 * 60_000L;
    private static final int READINGS = 600;

    @Test
    void flaggedWindowsCarryNoEventWhenCalibrationFallsBackToAllReadings() {
        long firstMs = Instant.now().toEpochMilli() - READINGS * STEP_MS;
        Note correction = new Note();
        correction.setTimestamp(wall(firstMs + 100 * STEP_MS));
        correction.setMeal(Note.CORRECTION_LABEL);
        correction.setInsulin(2.0);
        correction.setCarbs(0.0);

        assertThat(trainingSamples(firstMs, correction, List.of(), true))
                .anySatisfy(s -> assertThat(s.eventMs()).isNotNull());

        // Covers every reading, so excluding it would starve the fit and all of them are kept.
        GlycemicEvent flag = mock(GlycemicEvent.class);
        when(flag.getWindowStart()).thenReturn(wall(firstMs));
        when(flag.getWindowEnd()).thenReturn(wall(firstMs + READINGS * STEP_MS));
        assertThat(trainingSamples(firstMs, correction, List.of(flag), true))
                .isNotEmpty()
                .allSatisfy(s -> assertThat(s.eventMs()).isNull());
    }

    @Test
    void nothingIsLabelledWithProposalsOff() {
        long firstMs = Instant.now().toEpochMilli() - READINGS * STEP_MS;
        Note correction = new Note();
        correction.setTimestamp(wall(firstMs + 100 * STEP_MS));
        correction.setMeal(Note.CORRECTION_LABEL);
        correction.setInsulin(2.0);
        correction.setCarbs(0.0);

        assertThat(trainingSamples(firstMs, correction, List.of(), false))
                .isNotEmpty()
                .allSatisfy(s -> assertThat(s.eventMs()).isNull());
    }

    private static List<AnchorSample> trainingSamples(long firstMs, Note note, List<GlycemicEvent> flags,
                                                      boolean proposals) {
        CgmReadingRepository cgmRepo = mock(CgmReadingRepository.class);
        NoteRepository noteRepo = mock(NoteRepository.class);
        UserDigitalTwinRepository twinRepo = mock(UserDigitalTwinRepository.class);
        GlycemicEventRepository flagRepo = mock(GlycemicEventRepository.class);
        UserInsulinPreferencesService insulinPrefs = mock(UserInsulinPreferencesService.class);
        FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);
        DigitalTwinCalibrator fitter = mock(DigitalTwinCalibrator.class);
        HovorkaParameterService params = mock(HovorkaParameterService.class);

        when(toggles.isDigitalTwinEnabled()).thenReturn(true);
        when(toggles.isTwinProposalsEnabled()).thenReturn(proposals);
        when(toggles.isGlycemicEventDetectionEnabled()).thenReturn(true);
        when(twinRepo.findByUserId(USER)).thenReturn(Optional.empty());
        when(flagRepo.findByUserIdAndStateIn(eq(USER), any())).thenReturn(flags);
        double w = HovorkaParameters.DEFAULT_WEIGHT;
        when(params.buildRawForUser(USER)).thenReturn(new HovorkaParameters(
                HovorkaParameters.VG_PER_KG * w, HovorkaParameters.F01_PER_KG * w, HovorkaParameters.F01_PER_KG * w,
                HovorkaParameters.EGP0_PER_KG * w, HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45 / HovorkaParameterService.HALF_LIFE_TO_TMAX_G, 1.0, 2.2, w));
        when(insulinPrefs.getRapidIobParameters(USER)).thenReturn(new RapidInsulinIobParameters(4.5, 75.0));
        List<CgmReading> readings = new ArrayList<>();
        for (int i = 0; i < READINGS; i++) {
            CgmReading r = new CgmReading();
            r.setSgv(200);
            r.setDateTimestamp(firstMs + i * STEP_MS);
            readings.add(r);
        }
        when(cgmRepo.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(readings);
        when(noteRepo.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(note));
        when(fitter.calibrate(any(), any())).thenReturn(new DigitalTwinCalibrator.Result(TwinScales.neutral(),
                ResidualBiasModel.neutral(), PredictionUncertaintyModel.populationDefault(), 1.0,
                1.0, 100, 25, false, "LOW", "status"));

        DallaManGutModel gut = new DallaManGutModel();
        DigitalTwinCalibrationService calibration = new DigitalTwinCalibrationService(cgmRepo, noteRepo, null,
                twinRepo, null, flagRepo, params, new HovorkaOdeSolver(gut), gut, new BasalInsulinResolver(),
                insulinPrefs, mock(UserSettingsService.class), mock(DigitalTwinService.class), toggles, TwinScaleResets.passing());
        calibration.calibratorFactory = () -> fitter;
        calibration.windowScaleRepository = mock(TwinWindowScaleRepository.class);
        calibration.calibrateUser(USER);

        ArgumentCaptor<AnchorSampleSource> train = ArgumentCaptor.forClass(AnchorSampleSource.class);
        verify(fitter).calibrate(train.capture(), any());
        return train.getValue().replay(TwinScales.neutral(), che.glucosemonitorbe.hovorka.ActivityGains.NEUTRAL);
    }

    private static LocalDateTime wall(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    }
}
