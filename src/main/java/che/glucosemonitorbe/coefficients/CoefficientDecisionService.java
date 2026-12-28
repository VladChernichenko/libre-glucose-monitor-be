package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.service.UserSettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The user's answer to a verification that asks for one: bring the previous coefficients back, or keep
 * the new ones. Refused with {@link IllegalStateException} unless a record is AWAITING_DECISION.
 *
 * <p>The record is closed first, by a conditional update: of two concurrent answers only one gets the
 * row, and a failure to write the settings afterwards rolls the close back.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoefficientDecisionService {

    private final CoefficientVerificationRepository repository;
    private final UserSettingsService userSettingsService;
    private final FeatureToggleConfig featureToggleConfig;

    @Transactional
    public void restore(UUID userId) {
        CoefficientVerification v = close(userId, Status.CLOSED_RESTORED);
        userSettingsService.restoreCoefficients(userId, v.getPrevious());
        evictAfterCommit(userId);
    }

    @Transactional
    public void keep(UUID userId) {
        close(userId, Status.CLOSED_KEPT);
    }

    private CoefficientVerification close(UUID userId, Status outcome) {
        if (!featureToggleConfig.isCoefficientVerificationEnabled()) {
            throw new IllegalStateException("Coefficient verification is disabled");
        }
        CoefficientVerification v = repository
                .findFirstByUserIdAndStatusIn(userId, List.of(Status.AWAITING_DECISION))
                .orElseThrow(CoefficientDecisionService::nothingToDecide);
        if (repository.closeIfAwaiting(v.getId(), outcome, LocalDateTime.now()) == 0) {
            throw nothingToDecide();
        }
        log.info("Coefficient verification {} closed by userId={}: {}", v.getId(), userId, outcome);
        return v;
    }

    /** The eviction on write runs before the commit, so a read in between would cache the old values. */
    private void evictAfterCommit(UUID userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                userSettingsService.evict(userId);
            }
        });
    }

    private static IllegalStateException nothingToDecide() {
        return new IllegalStateException("No coefficient change is awaiting a decision");
    }
}
