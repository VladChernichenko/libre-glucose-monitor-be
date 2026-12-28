package che.glucosemonitorbe.service;

import che.glucosemonitorbe.dto.CoefficientsVerificationDTO;
import che.glucosemonitorbe.entity.IsfMealWindowSuggestion;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoefficientsVerificationServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 28, 12, 0);
    private final UUID userId = UUID.randomUUID();
    private final IsfMealWindowSuggestionRepository repo = mock(IsfMealWindowSuggestionRepository.class);
    private final CoefficientsVerificationService service = new CoefficientsVerificationService(repo);

    private void row(LocalDateTime accepted, LocalDateTime dismissed) {
        when(repo.findById(userId)).thenReturn(Optional.of(IsfMealWindowSuggestion.builder()
                .userId(userId).lastAcceptedAt(accepted).lastDismissedAt(dismissed).updatedAt(NOW).build()));
    }

    @Test
    void acceptedTwoDaysAgoIsActiveUntilThreeDaysAfterAcceptance() {
        LocalDateTime accepted = NOW.minusDays(2);
        row(accepted, null);
        CoefficientsVerificationDTO r = service.status(userId, NOW);
        assertThat(r.active()).isTrue();
        assertThat(r.acceptedAt()).isEqualTo(accepted);
        assertThat(r.verifiedUntil()).isEqualTo(accepted.plusDays(CoefficientsVerificationService.VERIFICATION_DAYS));
    }

    @Test
    void acceptedFourDaysAgoIsNotActive() {
        row(NOW.minusDays(4), null);
        CoefficientsVerificationDTO r = service.status(userId, NOW);
        assertThat(r.active()).isFalse();
    }

    @Test
    void exactlyAtVerifiedUntilIsNotActive() {
        row(NOW.minusDays(CoefficientsVerificationService.VERIFICATION_DAYS), null);
        assertThat(service.status(userId, NOW).active()).isFalse();
    }

    @Test
    void neverAcceptedIsNotActiveAndHasNoDates() {
        when(repo.findById(userId)).thenReturn(Optional.empty());
        CoefficientsVerificationDTO r = service.status(userId, NOW);
        assertThat(r.active()).isFalse();
        assertThat(r.acceptedAt()).isNull();
        assertThat(r.verifiedUntil()).isNull();
    }

    @Test
    void recentDismissWithoutAcceptDoesNotStartVerification() {
        row(null, NOW.minusHours(1));
        assertThat(service.status(userId, NOW).active()).isFalse();
    }

    @Test
    void dismissAfterAcceptDoesNotEndVerification() {
        row(NOW.minusDays(1), NOW.minusHours(1));
        assertThat(service.status(userId, NOW).active()).isTrue();
    }

    @Test
    void lookupFailureReturnsInactive() {
        when(repo.findById(userId)).thenThrow(new RuntimeException("db down"));
        assertThat(service.status(userId, NOW).active()).isFalse();
    }
}
