package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.sick.SickProfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CoefficientDecisionServiceTest {

    private final UUID userId = UUID.randomUUID();
    private final UUID recordId = UUID.randomUUID();
    private final CoefficientVerificationRepository repository = mock(CoefficientVerificationRepository.class);
    private final UserSettingsRepository settingsRepository = mock(UserSettingsRepository.class);
    private final ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("userSettings");
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final UserSettingsService userSettingsService = spy(new UserSettingsService(settingsRepository,
            toggles, mock(SickProfileService.class), cacheManager, repository, mock(TwinScaleReset.class)));
    private final CoefficientDecisionService service =
            new CoefficientDecisionService(repository, userSettingsService, toggles);

    private final CoefficientSet previous = new CoefficientSet(null, 2.1, null, 1.8, 2.0, null, 2.4, null);
    private final CoefficientSet applied = new CoefficientSet(2.8, 2.5, 3.0, 2.0, 2.2, 2.2, 2.2, 2.2);

    @BeforeEach
    void flagOn() {
        toggles.setCoefficientVerificationEnabled(true);
    }

    private void awaiting() {
        when(repository.findFirstByUserIdAndStatusIn(userId, List.of(Status.AWAITING_DECISION)))
                .thenReturn(Optional.of(CoefficientVerification.builder().id(recordId).userId(userId)
                        .status(Status.AWAITING_DECISION).previous(previous).applied(applied).build()));
    }

    private UserSettings stored() {
        UserSettings s = new UserSettings(userId);
        s.setAllWindowIsf(2.3);
        s.setIsfBreakfast(2.8);
        s.setIsfLunch(2.5);
        s.setIsfDinner(3.0);
        s.setIsfNight(2.0);
        when(settingsRepository.findByUserId(userId)).thenReturn(Optional.of(s));
        return s;
    }

    @Test
    void restoreWritesPreviousSetKeepingIsfWhereTheRecordHasNone() {
        awaiting();
        UserSettings s = stored();
        when(repository.closeIfAwaiting(eq(recordId), eq(Status.CLOSED_RESTORED), any())).thenReturn(1);

        service.restore(userId);

        verify(settingsRepository).save(s);
        assertThat(new CoefficientSet(s.getIsfBreakfast(), s.getIsfLunch(), s.getIsfDinner(), s.getIsfNight(),
                s.getCsfBreakfast(), s.getCsfLunch(), s.getCsfDinner(), s.getCsfNight()))
                .isEqualTo(new CoefficientSet(2.8, 2.1, 3.0, 1.8, 2.0, null, 2.4, null));
    }

    @Test
    void restoreClosesWithoutNewVerification() {
        awaiting();
        stored();
        when(repository.closeIfAwaiting(eq(recordId), eq(Status.CLOSED_RESTORED), any(LocalDateTime.class)))
                .thenReturn(1);

        service.restore(userId);

        verify(repository).closeIfAwaiting(eq(recordId), eq(Status.CLOSED_RESTORED), any(LocalDateTime.class));
        // Neither a new record nor a cancel over the closed one.
        verify(repository, never()).save(any());
        verify(repository, never()).saveAndFlush(any());
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    @Test
    void keepLeavesSettings() {
        awaiting();
        when(repository.closeIfAwaiting(eq(recordId), eq(Status.CLOSED_KEPT), any())).thenReturn(1);

        service.keep(userId);

        verify(repository).closeIfAwaiting(eq(recordId), eq(Status.CLOSED_KEPT), any());
        verifyNoInteractions(userSettingsService, settingsRepository);
    }

    @Test
    void restoreTwiceIs409() {
        // Both calls read the record as awaiting; only the conditional update tells them apart.
        awaiting();
        stored();
        when(repository.closeIfAwaiting(eq(recordId), eq(Status.CLOSED_RESTORED), any())).thenReturn(1, 0);

        service.restore(userId);
        assertThatThrownBy(() -> service.restore(userId)).isInstanceOf(IllegalStateException.class);

        verify(settingsRepository, times(1)).save(any());
    }

    @Test
    void noAwaitingRecordIsRefused() {
        assertThatThrownBy(() -> service.restore(userId)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.keep(userId)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(settingsRepository);
        verify(repository, never()).closeIfAwaiting(any(), any(), any());
    }

    @Test
    void flagOffIsRefusedAndNothingIsTouched() {
        toggles.setCoefficientVerificationEnabled(false);

        assertThatThrownBy(() -> service.restore(userId)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.keep(userId)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(repository, settingsRepository);
    }

    @Test
    void restoreEvictsCachedSettingsAgainAfterCommit() {
        awaiting();
        stored();
        when(repository.closeIfAwaiting(eq(recordId), eq(Status.CLOSED_RESTORED), any())).thenReturn(1);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.restore(userId);
            // A reader between the write and the commit caches the old values.
            cacheManager.getCache("userSettings").put(userId, "stale");
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(cacheManager.getCache("userSettings").get(userId)).isNull();
    }
}
