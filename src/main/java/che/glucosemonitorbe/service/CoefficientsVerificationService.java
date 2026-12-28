package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.Verdict;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.CoefficientsVerificationDTO;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/** Tells the dashboard where the verification of the last accepted coefficients stands. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoefficientsVerificationService {

    /** Days the forecast carries the "verifying new coefficients" note after an accept. */
    public static final int VERIFICATION_DAYS = 3;

    /** Days a closed verification is still reported, so the client can show its result. */
    static final int CLOSED_VISIBLE_DAYS = 3;

    private final IsfMealWindowSuggestionRepository repository;
    private final CoefficientVerificationRepository verificationRepository;
    private final FeatureToggleConfig featureToggleConfig;

    /** Never throws: a failed lookup is logged and reported as inactive. A dismiss never counts. */
    public CoefficientsVerificationDTO status(UUID userId, LocalDateTime now) {
        try {
            if (featureToggleConfig.isCoefficientVerificationEnabled()) {
                Optional<CoefficientVerification> record =
                        verificationRepository.findFirstByUserIdOrderByAcceptedAtDesc(userId);
                if (record.isPresent()) {
                    return of(record.get(), now);
                }
            }
            LocalDateTime accepted = repository.findById(userId)
                    .map(row -> row.getLastAcceptedAt()).orElse(null);
            if (accepted == null) {
                return CoefficientsVerificationDTO.inactive();
            }
            LocalDateTime until = accepted.plusDays(VERIFICATION_DAYS);
            return new CoefficientsVerificationDTO(now.isBefore(until), accepted, until);
        } catch (RuntimeException e) {
            log.warn("Coefficients verification unavailable for user={}: {}", userId, e.getMessage(), e);
            return CoefficientsVerificationDTO.inactive();
        }
    }

    private static CoefficientsVerificationDTO of(CoefficientVerification v, LocalDateTime now) {
        if (v.getClosedAt() != null && !now.isBefore(v.getClosedAt().plusDays(CLOSED_VISIBLE_DAYS))) {
            return CoefficientsVerificationDTO.inactive();
        }
        Verdict verdict = v.getVerdict();
        boolean hasErrors = verdict != Verdict.NOT_ENOUGH_DATA;
        return new CoefficientsVerificationDTO(v.getStatus() == Status.RUNNING,
                v.getAcceptedAt(), v.getVerifiedUntil(), v.getStatus().name(),
                verdict == null ? null : verdict.name(), v.isHypoTriggered(), v.getComparedPairs(),
                hasErrors ? v.getErrorOldMmol() : null, hasErrors ? v.getErrorNewMmol() : null,
                v.getHypoBefore(), v.getHypoAfter(), v.getId());
    }
}
