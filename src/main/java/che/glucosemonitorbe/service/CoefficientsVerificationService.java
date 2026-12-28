package che.glucosemonitorbe.service;

import che.glucosemonitorbe.dto.CoefficientsVerificationDTO;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/** Tells the dashboard whether the user accepted new coefficients within the verification period. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoefficientsVerificationService {

    /** Days the forecast carries the "verifying new coefficients" note after an accept. */
    public static final int VERIFICATION_DAYS = 3;

    private final IsfMealWindowSuggestionRepository repository;

    /** Never throws: a failed lookup is logged and reported as inactive. A dismiss never counts. */
    public CoefficientsVerificationDTO status(UUID userId, LocalDateTime now) {
        try {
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
}
