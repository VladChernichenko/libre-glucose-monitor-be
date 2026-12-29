package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.basal.BasalSuggestionService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.IsfMealWindowDTO;
import che.glucosemonitorbe.dto.IsfMealWindowProfileResponse;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.CarbRatioMealWindowProfileService;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.IsfMealWindowProfileService;
import che.glucosemonitorbe.service.IsfMealWindowSuggestionService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickProfileService;
import che.glucosemonitorbe.watch.TwinIsfService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A change of ISF or CSF neutralises the twin's dose scales. */
class TwinScaleResetTest {

    private static final LocalDateTime FITTED = LocalDateTime.of(2026, 12, 28, 3, 0);
    private static final LocalDateTime NOON = LocalDateTime.of(2026, 12, 29, 12, 0);

    private final UUID userId = UUID.randomUUID();
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final UserDigitalTwinRepository twinRepository = mock(UserDigitalTwinRepository.class);
    private final TwinWindowScaleRepository windowRepository = mock(TwinWindowScaleRepository.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final UserSettingsRepository settingsRepository = mock(UserSettingsRepository.class);
    private final CoefficientVerificationRepository verificationRepository = mock(CoefficientVerificationRepository.class);
    private final DigitalTwinCalibrationService calibration = mock(DigitalTwinCalibrationService.class);
    /** Refits that were queued, not yet run. */
    private final List<Runnable> queued = new ArrayList<>();

    private final UserSettings row = new UserSettings(userId);
    private final UserDigitalTwin twin = UserDigitalTwin.builder()
            .userId(userId).isfScale(1.2).agScale(1.1).applied(true).fittedAt(FITTED).build();

    private final ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("userSettings");

    private DigitalTwinService twinService;
    private TwinScaleReset reset;
    private UserSettingsService settingsService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
        toggles.setGammaAbsorptionEnabled(true);
        twin.setAbsorptionModel("GAMMA");
        row.setIsf(2.0);
        row.setIsfLunch(2.0);
        when(settingsRepository.findByUserId(userId)).thenReturn(Optional.of(row));
        when(settingsRepository.save(any(UserSettings.class))).thenAnswer(i -> i.getArgument(0));
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.of(twin));
        doAnswer(i -> {
            twin.setIsfScale(1.0);
            twin.setAgScale(1.0);
            return 1;
        }).when(twinRepository).neutraliseDoseScales(userId);

        ObjectProvider<DigitalTwinCalibrationService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(calibration);
        twinService = spy(new DigitalTwinService(twinRepository, toggles));
        reset = new TwinScaleReset(toggles, twinRepository, windowRepository, userRepository,
                settingsRepository, twinService, provider);
        reset.refitExecutor = queued::add;

        SickProfileService sick = mock(SickProfileService.class);
        when(sick.profile(any(), any())).thenReturn(SickProfile.EMPTY);
        settingsService = new UserSettingsService(settingsRepository, toggles, sick,
                cacheManager, verificationRepository, reset);
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void endTransaction() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    /** As Spring does: every afterCommit, then every afterCompletion; the transaction is then over. */
    private void commit() {
        List<TransactionSynchronization> done = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();
        done.forEach(TransactionSynchronization::afterCommit);
        done.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        TransactionSynchronizationManager.initSynchronization();
    }

    private void assertNeutral() {
        assertThat(twin.getIsfScale()).isEqualTo(1.0);
        assertThat(twin.getAgScale()).isEqualTo(1.0);
        verify(windowRepository).deleteByUserId(userId);
    }

    private void assertUntouched() {
        assertThat(twin.getIsfScale()).isEqualTo(1.2);
        assertThat(twin.getAgScale()).isEqualTo(1.1);
        verifyNoInteractions(windowRepository);
    }

    private double watchIsf() {
        return new TwinIsfService(twinService).effectiveIsf(userId, settingsService.getUserSettings(userId), NOON);
    }

    private void accept() {
        // Enough reliable corrections behind the fit for its day-wide scale to be proposed.
        when(windowRepository.findByUserId(userId)).thenReturn(List.of(TwinWindowScale.builder().userId(userId)
                .mealWindow(MealWindow.LUNCH).isfEvents(3).fittedAt(FITTED).build()));
        IsfMealWindowProfileService profile = mock(IsfMealWindowProfileService.class);
        when(profile.getProfile(userId)).thenReturn(IsfMealWindowProfileResponse.builder()
                .windows(Arrays.stream(MealWindow.values()).map(w -> IsfMealWindowDTO.builder()
                        .mealWindow(w.name()).isfMmolPerU(2.0).hasData(true).weightedSamples(8.0).build()).toList())
                .historyDays(14).minWeightedSamples(7.0).build());
        new IsfMealWindowSuggestionService(profile, settingsService, twinRepository,
                mock(IsfMealWindowSuggestionRepository.class), mock(CarbRatioMealWindowProfileService.class), toggles,
                verificationRepository, new TwinProposalSource(twinRepository, windowRepository, toggles),
                mock(BasalSuggestionService.class))
                .accept(userId, true, null);
    }

    @Test
    void acceptResetsScales() {
        accept();
        commit();

        assertThat(twin.getIsfScale()).isEqualTo(1.0);
        assertThat(twin.getAgScale()).isEqualTo(1.0);
        verify(windowRepository).deleteByUserId(userId);
        verify(userRepository).lockForTwinWrite(userId);
    }

    @Test
    void watchIsfEqualsSettingAfterAccept() {
        assertThat(watchIsf()).isCloseTo(2.4, within(1e-9)); // 2.0 x 1.2, now cached

        accept();
        commit();

        assertThat(row.getIsfLunch()).isEqualTo(2.4);
        assertThat(watchIsf()).isEqualTo(2.4); // the new setting, not 2.4 x 1.2
    }

    @Test
    void restoreResetsScales() {
        settingsService.restoreCoefficients(userId, new CoefficientSet(null, 1.8, null, null, 2.0, 2.0, 2.0, 2.0));
        commit();

        assertNeutral();
        assertThat(queued).hasSize(1);
    }

    @Test
    void manualIsfOrCsfChangeResetsScales() {
        UserSettingsDTO isf = new UserSettingsDTO();
        isf.setIsfNight(3.0);
        settingsService.saveUserSettings(userId, isf);
        UserSettingsDTO csf = new UserSettingsDTO();
        csf.setCsfDinner(2.5);
        settingsService.saveUserSettings(userId, csf);
        UserSettingsDTO base = new UserSettingsDTO();
        base.setIsf(2.6);
        settingsService.saveUserSettings(userId, base);

        verify(twinRepository, org.mockito.Mockito.times(3)).neutraliseDoseScales(userId);
        assertThat(twin.getIsfScale()).isEqualTo(1.0);
    }

    @Test
    void deletingSettingsResetsScales() {
        settingsService.deleteUserSettings(userId);
        commit();

        assertNeutral();
    }

    @Test
    void unrelatedSettingChangeDoesNot() {
        UserSettingsDTO request = new UserSettingsDTO();
        request.setCarbHalfLife(50);
        request.setIsfLunch(2.0); // unchanged
        settingsService.saveUserSettings(userId, request);
        settingsService.recordClientZone(userId, "Asia/Tbilisi", 240);
        commit();

        assertUntouched();
        assertThat(queued).isEmpty();
    }

    @Test
    void flagOffTouchesNothing() {
        toggles.setTwinProposalsEnabled(false);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsfLunch(2.4);
        settingsService.saveUserSettings(userId, request);
        commit();

        assertUntouched();
        assertThat(queued).isEmpty();
        verify(twinRepository, never()).neutraliseDoseScales(any());
        verifyNoInteractions(userRepository);
    }

    @Test
    void refitAndCacheInvalidationWaitForTheCommit() {
        assertThat(watchIsf()).isCloseTo(2.4, within(1e-9));
        reset.onCoefficientsChanged(userId);

        assertThat(queued).isEmpty();
        assertThat(watchIsf()).isCloseTo(2.4, within(1e-9));

        commit();

        assertThat(watchIsf()).isEqualTo(2.0);
        verify(calibration, never()).calibrateUser(userId); // asynchronous
        queued.forEach(Runnable::run);
        verify(calibration).calibrateUser(userId);
    }

    @Test
    void afterACommitTheTwinIsDroppedBeforeTheSettingsAndTheRefitComesLast() {
        Cache cache = cacheManager.getCache("userSettings");
        List<String> order = new ArrayList<>();
        doAnswer(i -> order.add(cache.get(userId) != null ? "twin, settings still cached" : "twin, too late"))
                .when(twinService).invalidate(userId);
        reset.refitExecutor = task -> {
            order.add(cache.get(userId) == null ? "refit, settings evicted" : "refit, too early");
            task.run();
        };

        for (Runnable write : List.<Runnable>of(
                () -> {
                    UserSettingsDTO request = new UserSettingsDTO();
                    request.setIsfLunch(2.4);
                    settingsService.saveUserSettings(userId, request);
                },
                () -> settingsService.restoreCoefficients(userId,
                        new CoefficientSet(null, 1.8, null, null, 2.0, 2.0, 2.0, 2.0)),
                () -> settingsService.deleteUserSettings(userId))) {
            order.clear();
            write.run();
            cache.put(userId, new UserSettingsDTO()); // a read before the commit caches the old values

            commit();

            assertThat(order).containsExactly("twin, settings still cached", "refit, settings evicted");
        }
    }

    @Test
    void changesBeforeTheRefitStartsShareOne() {
        for (int i = 0; i < 3; i++) {
            reset.onCoefficientsChanged(userId);
            commit();
        }

        assertThat(queued).hasSize(1);
        queued.remove(0).run();

        reset.onCoefficientsChanged(userId);
        commit();
        assertThat(queued).as("a later change is fitted again").hasSize(1);
    }

    @Test
    void aChangeDuringARefitQueuesAnotherOne() {
        doAnswer(i -> {
            reset.onCoefficientsChanged(userId);
            commit();
            return null;
        }).when(calibration).calibrateUser(userId);
        reset.onCoefficientsChanged(userId);
        commit();

        queued.remove(0).run();

        assertThat(queued).hasSize(1);
    }

    @Test
    void failedRefitLeavesTheScalesNeutral() {
        doThrow(new IllegalStateException("boom")).when(calibration).calibrateUser(userId);
        reset.onCoefficientsChanged(userId);
        commit();

        queued.forEach(Runnable::run);

        assertThat(twin.getIsfScale()).isEqualTo(1.0);
    }

    @Test
    void aFitOnTheCurrentCoefficientsIsWritten() {
        UserSettingsDTO fittedOn = settingsService.getUserSettings(userId);
        AtomicBoolean written = new AtomicBoolean();

        assertThat(reset.writeIfCurrent(userId, fittedOn, () -> written.set(true))).isTrue();

        assertThat(written).isTrue();
        verify(userRepository).lockForTwinWrite(userId);
    }

    @Test
    void aFitStartedOnOldCoefficientsIsNotWritten() {
        UserSettingsDTO fittedOn = settingsService.getUserSettings(userId);
        row.setCsfLunch(2.5);
        AtomicBoolean written = new AtomicBoolean();

        assertThat(reset.writeIfCurrent(userId, fittedOn, () -> written.set(true))).isFalse();

        assertThat(written).isFalse();
    }

    @Test
    void aFitIsWrittenWithoutChecksWhenTheFlagIsOff() {
        toggles.setTwinProposalsEnabled(false);
        AtomicBoolean written = new AtomicBoolean();

        reset.writeIfCurrent(userId, new UserSettingsDTO(), () -> written.set(true));

        assertThat(written).isTrue();
        verifyNoInteractions(userRepository);
    }

    @Test
    void aTwinLoadedWhileItWasInvalidatedIsNotCached() {
        when(twinRepository.findByUserId(userId)).thenAnswer(i -> {
            UserDigitalTwin stale = UserDigitalTwin.builder().userId(userId).isfScale(1.2).applied(true)
                    .absorptionModel("GAMMA").build();
            twinService.invalidate(userId); // the reset commits while this load is under way
            return Optional.of(stale);
        }).thenReturn(Optional.empty());

        twinService.activeScales(userId);

        assertThat(twinService.activeScales(userId)).isEmpty();
    }
}
