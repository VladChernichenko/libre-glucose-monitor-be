package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Keeps the twin's ISF and carb scales from being applied on top of coefficients they were not fitted
 * against: a change of ISF or CSF neutralises them, and a fit made on the old values is not written.
 * Both sides lock the user's row, so neither can slip between the other's reads and writes.
 */
@Slf4j
@Component
public class TwinScaleReset {

    private final FeatureToggleConfig featureToggleConfig;
    private final UserDigitalTwinRepository twinRepository;
    private final TwinWindowScaleRepository windowScaleRepository;
    private final UserRepository userRepository;
    private final UserSettingsRepository userSettingsRepository;
    private final DigitalTwinService digitalTwinService;
    /** A provider: the calibration service depends on this component. */
    private final ObjectProvider<DigitalTwinCalibrationService> calibration;

    /** Seam so tests can hold the refit back; one thread, as a fit is heavy. */
    Executor refitExecutor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "twin-refit");
        thread.setDaemon(true);
        return thread;
    });

    /** Users with a refit queued and not yet started: further changes share it. */
    private final Set<UUID> pendingRefits = ConcurrentHashMap.newKeySet();

    public TwinScaleReset(FeatureToggleConfig featureToggleConfig, UserDigitalTwinRepository twinRepository,
                          TwinWindowScaleRepository windowScaleRepository, UserRepository userRepository,
                          UserSettingsRepository userSettingsRepository, DigitalTwinService digitalTwinService,
                          ObjectProvider<DigitalTwinCalibrationService> calibration) {
        this.featureToggleConfig = featureToggleConfig;
        this.twinRepository = twinRepository;
        this.windowScaleRepository = windowScaleRepository;
        this.userRepository = userRepository;
        this.userSettingsRepository = userSettingsRepository;
        this.digitalTwinService = digitalTwinService;
        this.calibration = calibration;
    }

    /**
     * Neutralises the dose scales in the caller's transaction; once it commits, drops the cached twin
     * and then queues a refit. If that fails the scales stay neutral until the nightly run.
     *
     * <p>A caller that evicts cached settings after the commit registers that after this call, so the
     * order is: twin, settings, refit.
     */
    @Transactional
    public void onCoefficientsChanged(UUID userId) {
        if (!featureToggleConfig.isTwinProposalsEnabled()) return;
        userRepository.lockForTwinWrite(userId);
        twinRepository.neutraliseDoseScales(userId);
        windowScaleRepository.deleteByUserId(userId);
        afterCommit(() -> digitalTwinService.invalidate(userId), () -> queueRefit(userId));
    }

    /**
     * Runs {@code write}, the storing of a fit, in one transaction. With the flag on it is refused, and
     * false returned, when ISF or CSF are no longer those of {@code fittedOn}.
     */
    @Transactional
    public boolean writeIfCurrent(UUID userId, UserSettingsDTO fittedOn, Runnable write) {
        if (featureToggleConfig.isTwinProposalsEnabled()) {
            userRepository.lockForTwinWrite(userId);
            if (!stillCurrent(userId, fittedOn)) return false;
        }
        write.run();
        return true;
    }

    /** Read from the table, not the settings cache: that is evicted only after a commit. */
    private boolean stillCurrent(UUID userId, UserSettingsDTO fittedOn) {
        UserSettings now = userSettingsRepository.findByUserId(userId).orElseGet(() -> new UserSettings(userId));
        CoefficientSet current = new CoefficientSet(
                now.getIsfBreakfast(), now.getIsfLunch(), now.getIsfDinner(), now.getIsfNight(),
                now.getCsfBreakfast(), now.getCsfLunch(), now.getCsfDinner(), now.getCsfNight());
        return current.sameAs(CoefficientSet.of(fittedOn)) && CoefficientSet.same(now.getIsf(), fittedOn.getIsf());
    }

    private void queueRefit(UUID userId) {
        if (pendingRefits.add(userId)) refitExecutor.execute(() -> refit(userId));
    }

    private void refit(UUID userId) {
        // Before the fit reads anything: a change from here on queues another one.
        pendingRefits.remove(userId);
        try {
            calibration.getObject().calibrateUser(userId);
        } catch (RuntimeException e) {
            log.warn("Twin refit after a coefficient change failed for userId={}: {}", userId, e.getMessage());
        }
    }

    /** {@code last} runs once every synchronization's afterCommit is done. */
    private static void afterCommit(Runnable first, Runnable last) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            first.run();
            last.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                first.run();
            }

            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) last.run();
            }
        });
    }
}
