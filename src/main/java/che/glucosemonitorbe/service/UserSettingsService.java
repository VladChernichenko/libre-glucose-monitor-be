package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.TwinScaleReset;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.exception.InvalidConfigurationException;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.sick.SickProfileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

@Slf4j
@Service
@Transactional
@RequiredArgsConstructor
public class UserSettingsService {

    private final UserSettingsRepository userSettingsRepository;
    private final FeatureToggleConfig featureToggleConfig;
    private final SickProfileService sickProfileService;
    private final CacheManager cacheManager;
    private final CoefficientVerificationRepository verificationRepository;
    private final TwinScaleReset twinScaleReset;

    private static final String USER_SETTINGS_CACHE = "userSettings";
    
    /**
     * Get COB settings for a user, creating default settings if none exist
     * @param userId the user ID
     * @return COB settings DTO
     */
    /**
     * Get COB settings for a user, returning defaults if none exist.
     * BUG L3 fix: getUserSettings must NOT call repository.save - it is a read method
     * that is decorated with @Cacheable. Calling save from a @Cacheable method creates
     * a write-in-read side-effect that breaks caching semantics and causes unexpected
     * DataIntegrityViolationExceptions under concurrency (see C1).
     * Returns a default DTO (not persisted) when no settings row exists.
     */
    public UserSettingsDTO getUserSettings(UUID userId) {
        UserSettingsDTO raw = rawSettings(userId);
        ZoneId zone = UserZones.resolve(raw.getTimezone(), raw.getUtcOffsetMinutes());
        // The illness profile is read on every call, outside the cache: it changes on commands that
        // race with readers, and a stale cached profile would misprice doses until evicted.
        return raw.withSickProfile(sickProfileService.profile(userId, zone));
    }

    /**
     * The settings without the illness profile, cached in the {@code userSettings} cache. Programmatic
     * rather than {@code @Cacheable}: a self-call would bypass the Spring proxy, and a separate bean
     * would only move {@code convertToDTO}. The key matches the {@code @CacheEvict} methods.
     */
    private UserSettingsDTO rawSettings(UUID userId) {
        Cache cache = cacheManager.getCache(USER_SETTINGS_CACHE);
        return cache == null ? loadRaw(userId) : cache.get(userId, () -> loadRaw(userId));
    }

    private UserSettingsDTO loadRaw(UUID userId) {
        return userSettingsRepository.findByUserId(userId)
                .map(this::convertToDTO)
                .orElseGet(() -> {
                    UserSettingsDTO d = new UserSettingsDTO(null, userId, 1.0, 45, 240);
                    d.setCsfBreakfast(UserSettings.DEFAULT_CSF);
                    d.setCsfLunch(UserSettings.DEFAULT_CSF);
                    d.setCsfDinner(UserSettings.DEFAULT_CSF);
                    d.setCsfNight(UserSettings.DEFAULT_CSF);
                    d.setTargetGlucoseMmol(UserSettingsDTO.DEFAULT_TARGET_GLUCOSE_MMOL);
                    d.setRescueCarbsG(15);
                    return d;
                });
    }

    /** Drops the cached settings. Not needed for the illness profile, which is never cached. */
    @CacheEvict(value = "userSettings", key = "#userId")
    public void evict(UUID userId) {
    }
    
    /**
     * Every writer calls this besides its {@code @CacheEvict}: that one can run before an outer transaction
     * commits, and a read in between would cache the old values, with no TTL. Evicts through the cache
     * itself, as a self-call of {@link #evict} bypasses the Spring proxy.
     */
    private void evictAfterCommit(UUID userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Cache cache = cacheManager.getCache(USER_SETTINGS_CACHE);
                if (cache != null) cache.evict(userId);
            }
        });
    }

    /**
     * Create or update COB settings for a user
     * @param userId the user ID
     * @param settingsDTO the settings to save
     * @return the saved COB settings DTO
     */
    @CacheEvict(value = "userSettings", key = "#userId")
    public UserSettingsDTO saveUserSettings(UUID userId, UserSettingsDTO settingsDTO) {
        log.info("saveUserSettings request for userId={}: isf={}, carbHalfLife={}, " +
                        "maxCOBDuration={}, bodyWeightKg={}, isfBreakfast={}, isfLunch={}, isfDinner={}, isfNight={}, " +
                        "csfBreakfast={}, csfLunch={}, csfDinner={}, csfNight={}",
                userId, settingsDTO.getIsf(), settingsDTO.getCarbHalfLife(),
                settingsDTO.getMaxCOBDuration(), settingsDTO.getBodyWeightKg(),
                settingsDTO.getIsfBreakfast(), settingsDTO.getIsfLunch(), settingsDTO.getIsfDinner(),
                settingsDTO.getIsfNight(),
                settingsDTO.getCsfBreakfast(), settingsDTO.getCsfLunch(),
                settingsDTO.getCsfDinner(), settingsDTO.getCsfNight());

        UserSettings settings = userSettingsRepository.findByUserId(userId).orElseGet(() -> {
            UserSettings created = new UserSettings();
            created.setUserId(userId);
            return created;
        });
        // Taken before the update: the entity is changed in place.
        CoefficientSet before = CoefficientSet.of(convertToDTO(settings));
        Double baseIsfBefore = settings.getIsf();
        updateSettings(settings, settingsDTO);

        UserSettings savedSettings = userSettingsRepository.save(settings);
        log.info("saveUserSettings persisted for userId={}: isf={}, isfBreakfast={}, isfLunch={}, isfDinner={}, isfNight={}, " +
                        "csfBreakfast={}, csfLunch={}, csfDinner={}, csfNight={}",
                userId, savedSettings.getIsf(), savedSettings.getIsfBreakfast(),
                savedSettings.getIsfLunch(), savedSettings.getIsfDinner(), savedSettings.getIsfNight(),
                savedSettings.getCsfBreakfast(), savedSettings.getCsfLunch(),
                savedSettings.getCsfDinner(), savedSettings.getCsfNight());
        UserSettingsDTO saved = convertToDTO(savedSettings);
        boolean windowsChanged = !before.sameAs(CoefficientSet.of(saved));
        boolean baseIsfChanged = !CoefficientSet.same(baseIsfBefore, saved.getIsf());
        if (windowsChanged || baseIsfChanged) {
            // A base ISF change moves a window only where the verified sets leave that window unset.
            cancelOpenVerification(userId, v -> windowsChanged
                    || v.getPrevious().hasUnsetIsfWindow() || v.getApplied().hasUnsetIsfWindow());
            twinScaleReset.onCoefficientsChanged(userId);
        }
        evictAfterCommit(userId); // after the twin reset, whose cache must be dropped first
        return saved;
    }

    /**
     * Writes all eight coefficients of {@code set}, nulls included ({@link #saveUserSettings} skips nulls),
     * and nothing else. Does not touch verification records: the caller has closed the one it restores.
     */
    @CacheEvict(value = "userSettings", key = "#userId")
    public void restoreCoefficients(UUID userId, CoefficientSet set) {
        UserSettings settings = userSettingsRepository.findByUserId(userId).orElseGet(() -> {
            UserSettings created = new UserSettings();
            created.setUserId(userId);
            return created;
        });
        settings.setIsfBreakfast(set.isfBreakfast());
        settings.setIsfLunch(set.isfLunch());
        settings.setIsfDinner(set.isfDinner());
        settings.setIsfNight(set.isfNight());
        settings.setCsfBreakfast(set.csfBreakfast());
        settings.setCsfLunch(set.csfLunch());
        settings.setCsfDinner(set.csfDinner());
        settings.setCsfNight(set.csfNight());
        userSettingsRepository.save(settings);
        twinScaleReset.onCoefficientsChanged(userId);
        evictAfterCommit(userId);
        log.info("restoreCoefficients for userId={}: {}", userId, set);
    }

    /** A verification judges the coefficients it was started with, so changing them ends it. */
    private void cancelOpenVerification(UUID userId, Predicate<CoefficientVerification> affected) {
        verificationRepository
                .findFirstByUserIdAndStatusIn(userId, List.of(Status.RUNNING, Status.AWAITING_DECISION))
                .filter(affected)
                .ifPresent(v -> {
                    // Conditional: the user may have decided on the record since it was read.
                    if (verificationRepository.cancelIfOpen(v.getId(), LocalDateTime.now()) > 0) {
                        log.info("Cancelled coefficient verification {} for userId={}: coefficients changed",
                                v.getId(), userId);
                    }
                });
    }
    
    /**
     * Delete COB settings for a user
     * @param userId the user ID
     */
    @CacheEvict(value = "userSettings", key = "#userId")
    public void deleteUserSettings(UUID userId) {
        userSettingsRepository.deleteByUserId(userId);
        cancelOpenVerification(userId, v -> true);
        twinScaleReset.onCoefficientsChanged(userId);
        evictAfterCommit(userId);
    }
    
    /**
     * Check if COB settings exist for a user
     * @param userId the user ID
     * @return true if settings exist, false otherwise
     */
    public boolean hasUserSettings(UUID userId) {
        return userSettingsRepository.existsByUserId(userId);
    }
    
    /**
     * Update settings entity with DTO values
     * @param settings the settings entity to update
     * @param settingsDTO the DTO with new values
     */
    private void updateSettings(UserSettings settings, UserSettingsDTO settingsDTO) {
        if (settingsDTO.getCsfBreakfast() != null) {
            settings.setCsfBreakfast(settingsDTO.getCsfBreakfast());
        }
        if (settingsDTO.getCsfLunch() != null) {
            settings.setCsfLunch(settingsDTO.getCsfLunch());
        }
        if (settingsDTO.getCsfDinner() != null) {
            settings.setCsfDinner(settingsDTO.getCsfDinner());
        }
        if (settingsDTO.getCsfNight() != null) {
            settings.setCsfNight(settingsDTO.getCsfNight());
        }
        if (settingsDTO.getIsf() != null) {
            settings.setIsf(settingsDTO.getIsf());
        }
        if (settingsDTO.getCarbHalfLife() != null) {
            settings.setCarbHalfLife(settingsDTO.getCarbHalfLife());
        }
        if (settingsDTO.getMaxCOBDuration() != null) {
            settings.setMaxCOBDuration(settingsDTO.getMaxCOBDuration());
        }
        // bodyWeightKg is optional - only update if explicitly provided
        if (settingsDTO.getBodyWeightKg() != null) {
            settings.setBodyWeightKg(settingsDTO.getBodyWeightKg());
        }
        // Manual per-meal-window ISF overrides - only update if explicitly provided.
        if (settingsDTO.getIsfBreakfast() != null) {
            settings.setIsfBreakfast(settingsDTO.getIsfBreakfast());
        }
        if (settingsDTO.getIsfLunch() != null) {
            settings.setIsfLunch(settingsDTO.getIsfLunch());
        }
        if (settingsDTO.getIsfDinner() != null) {
            settings.setIsfDinner(settingsDTO.getIsfDinner());
        }
        if (settingsDTO.getIsfNight() != null) {
            settings.setIsfNight(settingsDTO.getIsfNight());
        }
        if (settingsDTO.getTargetGlucoseMmol() != null) {
            settings.setTargetGlucoseMmol(settingsDTO.getTargetGlucoseMmol());
        }
        if (settingsDTO.getRescueCarbsG() != null) {
            settings.setRescueCarbsG(settingsDTO.getRescueCarbsG());
        }
        if (settingsDTO.getPredictionEngine() != null) {
            if (settingsDTO.getPredictionEngine() != PredictionEngine.HOVORKA
                    && !featureToggleConfig.isEmpiricalTwinEnabled()) {
                throw new InvalidConfigurationException(
                        "Prediction engine " + settingsDTO.getPredictionEngine() + " is not enabled");
            }
            settings.setPredictionEngine(settingsDTO.getPredictionEngine());
        }
    }

    /**
     * Convert entity to DTO.
     */
    /**
     * Records the user's time zone (IANA id, plus the raw offset as a fallback) observed on a
     * dashboard request.
     *
     * <p>The nightly digital-twin calibration is a batch job with no request context, but it must
     * reconcile {@code notes.timestamp} (local wall time) with {@code cgm_readings.date_timestamp}
     * (true UTC epochs). This is the only place the offset is observable, so it is captured here.
     * Callers must invoke this only when a value actually changes - the dashboard polls every
     * 30 s and an unconditional write would evict the settings cache on every poll.</p>
     */
    @CacheEvict(value = "userSettings", key = "#userId")
    @Transactional
    public void recordClientZone(UUID userId, String timezone, Integer offsetMinutes) {
        if (timezone == null && offsetMinutes == null) return;
        // A new user has no settings row until they save settings. Without one the zone was dropped,
        // every wall-time conversion fell back to UTC, and forecasts frozen at a log were made on a
        // clock hours away from the notes (the meal just logged left out, drawn hours early). The new
        // row carries the entity defaults, which are the same values getUserSettings already served.
        UserSettings settings = userSettingsRepository.findByUserId(userId).orElseGet(() -> {
            UserSettings created = new UserSettings();
            created.setUserId(userId);
            return created;
        });
        if (timezone != null)      settings.setTimezone(timezone);
        if (offsetMinutes != null) settings.setUtcOffsetMinutes(offsetMinutes);
        userSettingsRepository.save(settings);
        evictAfterCommit(userId);
        log.info("Recorded client zone tz={} offset={} min for user {}",
                timezone, offsetMinutes, userId);
    }

    private UserSettingsDTO convertToDTO(UserSettings settings) {
        UserSettingsDTO dto = new UserSettingsDTO(
            settings.getId(),
            settings.getUserId(),
            settings.getIsf(),
            settings.getCarbHalfLife(),
            settings.getMaxCOBDuration(),
            settings.getBodyWeightKg(),
            settings.getIsfBreakfast(),
            settings.getIsfLunch(),
            settings.getIsfDinner(),
            settings.getIsfNight()
        );
        dto.setTimezone(settings.getTimezone());
        dto.setUtcOffsetMinutes(settings.getUtcOffsetMinutes());
        dto.setPredictionEngine(settings.getPredictionEngine());
        dto.setTargetGlucoseMmol(settings.getTargetGlucoseMmol());
        dto.setRescueCarbsG(settings.getRescueCarbsG());
        dto.setCsfBreakfast(settings.getCsfBreakfast());
        dto.setCsfLunch(settings.getCsfLunch());
        dto.setCsfDinner(settings.getCsfDinner());
        dto.setCsfNight(settings.getCsfNight());
        return dto;
    }
}
