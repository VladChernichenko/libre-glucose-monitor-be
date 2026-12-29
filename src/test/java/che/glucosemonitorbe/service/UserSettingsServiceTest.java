package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickProfileService;
import che.glucosemonitorbe.sick.SickSeverity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@SuppressWarnings("null")
class UserSettingsServiceTest {

    @Mock
    private UserSettingsRepository repository;

    @Mock
    private SickProfileService sickProfileService;

    @Mock
    private che.glucosemonitorbe.config.FeatureToggleConfig featureToggleConfig;

    private final org.springframework.cache.concurrent.ConcurrentMapCacheManager cacheManager =
            new org.springframework.cache.concurrent.ConcurrentMapCacheManager("userSettings");

    @Mock
    private CoefficientVerificationRepository verificationRepository;

    @Mock
    private che.glucosemonitorbe.coefficients.TwinScaleReset twinScaleReset;

    private UserSettingsService service;

    @org.junit.jupiter.api.BeforeEach
    void noSickness() {
        service = new UserSettingsService(repository, featureToggleConfig, sickProfileService, cacheManager,
                verificationRepository, twinScaleReset);
        lenient().when(sickProfileService.profile(any(UUID.class), any(java.time.ZoneId.class)))
                .thenReturn(SickProfile.EMPTY);
    }

    @Test
    void getUserSettingsAttachesTheSickProfile() {
        UUID userId = UUID.randomUUID();
        LocalDateTime from = LocalDateTime.of(2026, 11, 10, 8, 0);
        SickProfile sick = new SickProfile(List.of(new SickProfile.Span(
                from, null, from.plusHours(5), SickSeverity.SEVERE)), null);
        when(sickProfileService.profile(eq(userId), any(java.time.ZoneId.class))).thenReturn(sick);
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());

        UserSettingsDTO result = service.getUserSettings(userId);

        assertEquals(sick, result.getSickProfile());
    }

    @Test
    void theIllnessProfileIsReReadOnEveryCallEvenWhenTheSettingsAreCached() {
        UUID userId = UUID.randomUUID();
        LocalDateTime from = LocalDateTime.of(2026, 11, 10, 8, 0);
        SickProfile sick = new SickProfile(List.of(new SickProfile.Span(
                from, null, from.plusHours(5), SickSeverity.SEVERE)), null);
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());
        when(sickProfileService.profile(eq(userId), any(java.time.ZoneId.class)))
                .thenReturn(sick).thenReturn(SickProfile.EMPTY);

        UserSettingsDTO during = service.getUserSettings(userId);
        // the episode ends: no evict, no cache clear
        UserSettingsDTO after = service.getUserSettings(userId);

        assertEquals(1.0, after.getSickProfile().isfMultiplierAt(from.plusHours(1)));
        assertEquals(sick, during.getSickProfile(), "the earlier result is not mutated");
        verify(repository, times(1)).findByUserId(userId); // settings themselves came from the cache
        assertSame(SickProfile.EMPTY, cacheManager.getCache("userSettings").get(userId, UserSettingsDTO.class)
                .getSickProfile(), "the cached instance carries no profile");
    }

    @Test
    void evictIsACacheEvictOnTheUserSettingsCache() throws Exception {
        var method = UserSettingsService.class.getMethod("evict", UUID.class);
        var evict = method.getAnnotation(org.springframework.cache.annotation.CacheEvict.class);

        assertNotNull(evict);
        assertEquals("userSettings", evict.value()[0]);
        assertEquals("#userId", evict.key());
    }

    @Test
    void getUserSettingsCreatesDefaultsWhenMissing() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());

        UserSettingsDTO result = service.getUserSettings(userId);

        assertNotNull(result);
        assertEquals(userId, result.getUserId());
        assertEquals(45, result.getCarbHalfLife());
        // every meal window gets the default CSF 2.0, so ISF 1.0 calculates 5 g/U
        assertEquals(2.0, result.getCsfBreakfast());
        assertEquals(2.0, result.getCsfLunch());
        assertEquals(2.0, result.getCsfDinner());
        assertEquals(2.0, result.getCsfNight());
        assertEquals(5.0, result.getGramsPerUnitBreakfast(), 1e-9);
        assertEquals(5.0, result.getGramsPerUnitNight(), 1e-9);
    }

    @Test
    void newUserDefaultsCsfToTwo() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());

        UserSettingsDTO result = service.getUserSettings(userId);

        for (MealWindow w : MealWindow.values()) {
            assertEquals(2.0, result.getCsf(w));
            assertEquals(5.0, result.getWindowGramsPerUnit(w), 1e-9);
        }
    }

    @Test
    void saveUserSettingsUpdatesExistingEntity() {
        UUID userId = UUID.randomUUID();
        UserSettings existing = new UserSettings(userId, 1.0, 45, 240);
        when(repository.findByUserId(userId)).thenReturn(Optional.of(existing));
        when(repository.save(existing)).thenReturn(existing);

        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsf(0.9);
        request.setCarbHalfLife(50);
        request.setMaxCOBDuration(300);

        UserSettingsDTO result = service.saveUserSettings(userId, request);

        assertEquals(0.9, result.getIsf());
        assertEquals(50, result.getCarbHalfLife());
        assertEquals(300, result.getMaxCOBDuration());
    }

    @Test
    void deleteAndExistsDelegateToRepository() {
        UUID userId = UUID.randomUUID();
        when(repository.existsByUserId(userId)).thenReturn(false);

        service.deleteUserSettings(userId);
        boolean exists = service.hasUserSettings(userId);

        verify(repository).deleteByUserId(userId);
        assertFalse(exists);
    }

    // -- L3: getUserSettings must not perform DB saves (side-effect in @Cacheable) ----

    /**
     * BUG: L3 - UserSettingsService.getUserSettings is annotated @Cacheable but when no
     * settings exist it calls createDefaultSettings, which does a DB INSERT (save).
     * A read method annotated @Cacheable must not have side-effects because:
     *   1. The cache may serve subsequent calls, bypassing the save.
     *   2. It violates the principle of least surprise for callers expecting a read.
     *
     * This test verifies that getUserSettings does NOT call repository.save when invoked.
     * It FAILS because the current implementation always saves default settings on first
     * access (the save IS called).
     *
     * Note: Spring's @Cacheable proxy is bypassed when calling the method directly on
     * the service (same-bean invocation), so the save IS reached in tests - which is
     * exactly what we want to document as the bug.
     */
    // -- C1: TOCTOU race in getUserSettings creates duplicate default settings --

    /**
     * // BUG: C1 - UserSettingsService.getUserSettings is non-atomic: it first calls
     * findByUserId, then (if absent) calls save. Under concurrent requests, two threads
     * can both see "no settings" and both attempt to insert, causing a
     * DataIntegrityViolationException from the unique constraint on userId.
     * The service must handle this race gracefully - either by using an atomic upsert
     * or by catching the constraint violation and retrying the read.
     *
     * This test simulates the race: findByUserId returns empty, but save throws
     * DataIntegrityViolationException (as if a concurrent insert just won the race).
     * The service must recover and return valid settings rather than propagating the error.
     * It FAILS against current code because the exception is not handled.
     */
    @Test
    void c1_getUserSettings_mustHandleConcurrentInsertGracefully() {
        UUID userId = UUID.randomUUID();

        UserSettings existingSettings = new UserSettings(userId);

        // First call: no settings found (concurrent thread hasn't inserted yet)
        when(repository.findByUserId(userId))
                .thenReturn(Optional.empty())  // first call - race window
                .thenReturn(Optional.of(existingSettings)); // retry read after conflict

        // BUG: currently propagates DataIntegrityViolationException - this FAILS
        assertThatNoException()
                .as("getUserSettings must not propagate DataIntegrityViolationException "
                        + "caused by concurrent default-settings insert (BUG: C1)")
                .isThrownBy(() -> service.getUserSettings(userId));
    }

    @Test
    void l3_getUserSettings_mustNotCallRepositorySave() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());

        service.getUserSettings(userId);

        // BUG: repository.save IS called (createDefaultSettings) - this FAILS
        verify(repository, never()).save(any(UserSettings.class));
    }

    @Test
    void saveStoresCsfAndIgnoresRatio() {
        UUID userId = UUID.randomUUID();
        UserSettings existing = new UserSettings(userId);
        existing.setCsfLunch(1.5);
        when(repository.findByUserId(userId)).thenReturn(Optional.of(existing));
        when(repository.save(any(UserSettings.class))).thenAnswer(inv -> inv.getArgument(0));
        UserSettingsDTO in = new UserSettingsDTO();
        in.setCsfBreakfast(2.5);

        UserSettingsDTO out = service.saveUserSettings(userId, in);

        assertEquals(2.5, existing.getCsfBreakfast());
        assertEquals(1.5, existing.getCsfLunch(), "null leaves a window unchanged");
        assertEquals(2.0, existing.getCsfDinner(), "unsent windows keep the row's value");
        assertEquals(2.5, out.getCsfBreakfast());
        assertEquals(1.5, out.getCsfLunch());
        assertEquals(2.0, out.getCsfNight());
        assertEquals(4.0, out.getGramsPerUnitBreakfast(), 1e-9);   // 10 * ISF 1.0 / 2.5, calculated not stored
        assertEquals(10.0 / 1.5, out.getGramsPerUnitLunch(), 1e-9);
    }

    @Test
    void aNewSettingsRowDefaultsEveryWindowToCsfTwo() {
        UserSettings row = new UserSettings(UUID.randomUUID());

        assertEquals(2.0, row.getCsfBreakfast());
        assertEquals(2.0, row.getCsfLunch());
        assertEquals(2.0, row.getCsfDinner());
        assertEquals(2.0, row.getCsfNight());
        assertEquals(2.0, new UserSettings().getCsfLunch());
    }

    @Test
    void recordClientZone_newUserWithoutASettingsRow_getsARowWithTheZoneAndTheDefaults() {
        // 2026-12-26: a new user's zone was dropped, so forecasts frozen at a log ran on UTC wall time.
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());

        service.recordClientZone(userId, "Asia/Tbilisi", 240);

        org.mockito.ArgumentCaptor<che.glucosemonitorbe.entity.UserSettings> saved =
                org.mockito.ArgumentCaptor.forClass(che.glucosemonitorbe.entity.UserSettings.class);
        verify(repository).save(saved.capture());
        assertEquals(userId, saved.getValue().getUserId());
        assertEquals("Asia/Tbilisi", saved.getValue().getTimezone());
        assertEquals(240, saved.getValue().getUtcOffsetMinutes());
        // The same values getUserSettings served without a row, so nothing about dosing changes.
        assertEquals(1.0, saved.getValue().getIsf());
        assertEquals(che.glucosemonitorbe.entity.UserSettings.DEFAULT_CSF, saved.getValue().getCsfLunch());
        assertEquals(45, saved.getValue().getCarbHalfLife());
        assertEquals(240, saved.getValue().getMaxCOBDuration());
    }

    @Test
    void recordClientZone_existingRow_keepsItsSettings() {
        UUID userId = UUID.randomUUID();
        che.glucosemonitorbe.entity.UserSettings row = new che.glucosemonitorbe.entity.UserSettings();
        row.setUserId(userId);
        row.setIsf(2.4);
        when(repository.findByUserId(userId)).thenReturn(Optional.of(row));

        service.recordClientZone(userId, "Asia/Tbilisi", null);

        verify(repository).save(row);
        assertEquals("Asia/Tbilisi", row.getTimezone());
        assertEquals(2.4, row.getIsf());
    }

    @Test
    void recordClientZone_nothingToRecord_writesNothing() {
        service.recordClientZone(UUID.randomUUID(), null, null);
        verify(repository, never()).save(any());
    }

    // -- a read between a write and its commit caches the old values ----------------------

    /** Runs {@code write} in an open transaction, caches a stale value before the commit, then commits. */
    private void assertStaleValueIsDroppedAtCommit(UUID userId, Runnable write) {
        var cache = cacheManager.getCache("userSettings");
        TransactionSynchronizationManager.initSynchronization();
        try {
            write.run();
            cache.put(userId, "stale");
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertNull(cache.get(userId));
    }

    @Test
    void saveEvictsAgainAfterCommit() {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setCarbHalfLife(50);
        assertStaleValueIsDroppedAtCommit(userId, () -> service.saveUserSettings(userId, request));
    }

    @Test
    void restoreEvictsAgainAfterCommit() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.of(new UserSettings(userId)));
        assertStaleValueIsDroppedAtCommit(userId, () -> service.restoreCoefficients(userId, isfWindows(2.0)));
    }

    @Test
    void deleteEvictsAgainAfterCommit() {
        UUID userId = UUID.randomUUID();
        assertStaleValueIsDroppedAtCommit(userId, () -> service.deleteUserSettings(userId));
    }

    @Test
    void recordingTheZoneEvictsAgainAfterCommit() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserId(userId)).thenReturn(Optional.of(new UserSettings(userId)));
        assertStaleValueIsDroppedAtCommit(userId, () -> service.recordClientZone(userId, "Asia/Tbilisi", 240));
    }

    // -- a manual change of coefficients cancels the open coefficient verification --

    private UserSettings storedRow(UUID userId) {
        UserSettings row = new UserSettings(userId);
        row.setIsfLunch(2.0);
        when(repository.findByUserId(userId)).thenReturn(Optional.of(row));
        when(repository.save(row)).thenReturn(row);
        return row;
    }

    private CoefficientVerification openVerification(UUID userId, Status status) {
        CoefficientVerification open = CoefficientVerification.builder()
                .id(UUID.randomUUID()).userId(userId).status(status).build();
        when(verificationRepository.findFirstByUserIdAndStatusIn(userId,
                List.of(Status.RUNNING, Status.AWAITING_DECISION))).thenReturn(Optional.of(open));
        return open;
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"RUNNING", "AWAITING_DECISION"})
    void savingChangedCoefficientCancelsOpenVerification(Status status) {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        CoefficientVerification open = openVerification(userId, status);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsfLunch(2.4);

        service.saveUserSettings(userId, request);

        verify(verificationRepository).cancelIfOpen(eq(open.getId()), any(LocalDateTime.class));
        verify(verificationRepository, never()).save(any());
    }

    @Test
    void savingChangedCarbCoefficientCancelsOpenVerification() {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        CoefficientVerification open = openVerification(userId, Status.RUNNING);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setCsfNight(2.5);

        service.saveUserSettings(userId, request);

        verify(verificationRepository).cancelIfOpen(eq(open.getId()), any(LocalDateTime.class));
    }

    @Test
    void savingOtherSettingsKeepsVerification() {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setCarbHalfLife(50);
        request.setTargetGlucoseMmol(6.0);

        service.saveUserSettings(userId, request);

        verifyNoInteractions(verificationRepository);
    }

    @Test
    void savingSameCoefficientsKeepsVerification() {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsfLunch(2.001);
        request.setCsfLunch(2.001);

        service.saveUserSettings(userId, request);

        verifyNoInteractions(verificationRepository);
    }

    @Test
    void deletingSettingsCancelsOpenVerification() {
        UUID userId = UUID.randomUUID();
        CoefficientVerification open = openVerification(userId, Status.RUNNING);

        service.deleteUserSettings(userId);

        verify(verificationRepository).cancelIfOpen(eq(open.getId()), any(LocalDateTime.class));
        verify(verificationRepository, never()).save(any());
    }

    private static CoefficientSet isfWindows(Double lunch) {
        return new CoefficientSet(2.0, lunch, 2.0, 2.0, null, null, null, null);
    }

    private CoefficientVerification saveBaseIsf(Double isf, Double previousLunch, Double appliedLunch) {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        CoefficientVerification open = openVerification(userId, Status.RUNNING);
        open.setPrevious(isfWindows(previousLunch));
        open.setApplied(isfWindows(appliedLunch));
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsf(isf);
        service.saveUserSettings(userId, request);
        return open;
    }

    @Test
    void baseIsfChangeCancelsWhenAPreviousWindowIsUnset() {
        CoefficientVerification v = saveBaseIsf(1.5, null, 2.0);
        verify(verificationRepository).cancelIfOpen(eq(v.getId()), any(LocalDateTime.class));
    }

    @Test
    void baseIsfChangeCancelsWhenAnAppliedWindowIsUnset() {
        CoefficientVerification v = saveBaseIsf(1.5, 2.0, null);
        verify(verificationRepository).cancelIfOpen(eq(v.getId()), any(LocalDateTime.class));
    }

    @Test
    void baseIsfChangeKeepsVerificationWhenEveryWindowIsSet() {
        saveBaseIsf(1.5, 2.0, 2.0);
        verify(verificationRepository, never()).cancelIfOpen(any(), any());
    }

    @Test
    void sameBaseIsfKeepsVerification() {
        UUID userId = UUID.randomUUID();
        storedRow(userId);
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsf(1.001);

        service.saveUserSettings(userId, request);

        verifyNoInteractions(verificationRepository);
    }
}
