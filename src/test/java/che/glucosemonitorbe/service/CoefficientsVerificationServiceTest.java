package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.Verdict;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.CoefficientsVerificationDTO;
import che.glucosemonitorbe.entity.IsfMealWindowSuggestion;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CoefficientsVerificationServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 28, 12, 0);
    private final UUID userId = UUID.randomUUID();
    private final IsfMealWindowSuggestionRepository repo = mock(IsfMealWindowSuggestionRepository.class);
    private final CoefficientVerificationRepository verifications = mock(CoefficientVerificationRepository.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final CoefficientsVerificationService service =
            new CoefficientsVerificationService(repo, verifications, toggles);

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

    private CoefficientVerification.CoefficientVerificationBuilder record(Status status) {
        return CoefficientVerification.builder().id(UUID.randomUUID()).userId(userId).status(status)
                .acceptedAt(NOW.minusDays(4)).verifiedUntil(NOW.minusDays(1));
    }

    private CoefficientsVerificationDTO statusOf(CoefficientVerification v) {
        toggles.setCoefficientVerificationEnabled(true);
        when(verifications.findFirstByUserIdOrderByAcceptedAtDesc(userId)).thenReturn(Optional.of(v));
        return service.status(userId, NOW);
    }

    @Test
    void statusReportsVerdictAndNumbers() {
        CoefficientVerification v = record(Status.AWAITING_DECISION).verdict(Verdict.WORSE).comparedPairs(11)
                .errorOldMmol(1.3).errorNewMmol(1.9).hypoBefore(1).hypoAfter(1).build();

        CoefficientsVerificationDTO r = statusOf(v);

        assertThat(r).isEqualTo(new CoefficientsVerificationDTO(false, NOW.minusDays(4), NOW.minusDays(1),
                "AWAITING_DECISION", "WORSE", false, 11, 1.3, 1.9, 1, 1, v.getId()));
    }

    @Test
    void awaitingDecisionIsNotActive() {
        assertThat(statusOf(record(Status.AWAITING_DECISION).verifiedUntil(NOW.plusDays(1)).build()).active())
                .isFalse();
    }

    @Test
    void runningIsActiveEvenPastItsDueTime() {
        CoefficientsVerificationDTO r = statusOf(record(Status.RUNNING).build());
        assertThat(r.active()).isTrue();
        assertThat(r.status()).isEqualTo("RUNNING");
    }

    @Test
    void hypoTriggeredRecordHasNullsNotZeros() {
        CoefficientsVerificationDTO r = statusOf(record(Status.AWAITING_DECISION).hypoTriggered(true)
                .hypoBefore(0).hypoAfter(2).build());

        assertThat(r.hypoTriggered()).isTrue();
        assertThat(r.verdict()).isNull();
        assertThat(r.comparedPairs()).isNull();
        assertThat(r.errorOldMmol()).isNull();
        assertThat(r.errorNewMmol()).isNull();
        assertThat(r.hypoBefore()).isZero();
        assertThat(r.hypoAfter()).isEqualTo(2);
    }

    @Test
    void notEnoughDataHidesErrors() {
        CoefficientsVerificationDTO r = statusOf(record(Status.CLOSED_KEPT).closedAt(NOW.minusHours(1))
                .verdict(Verdict.NOT_ENOUGH_DATA).comparedPairs(3).errorOldMmol(0.0).errorNewMmol(0.0).build());

        assertThat(r.comparedPairs()).isEqualTo(3);
        assertThat(r.errorOldMmol()).isNull();
        assertThat(r.errorNewMmol()).isNull();
    }

    @Test
    void closedRecordIsReportedForThreeDays() {
        CoefficientsVerificationDTO r =
                statusOf(record(Status.CLOSED_RESTORED).closedAt(NOW.minusDays(3).plusMinutes(1)).build());
        assertThat(r.status()).isEqualTo("CLOSED_RESTORED");
        assertThat(r.active()).isFalse();
    }

    @Test
    void closedRecordDisappearsAfterThreeDays() {
        row(NOW.minusDays(1), null);
        assertThat(statusOf(record(Status.CLOSED_KEPT).closedAt(NOW.minusDays(3)).build()))
                .isEqualTo(CoefficientsVerificationDTO.inactive());
    }

    @Test
    void withoutARecordTheAcceptDateDecides() {
        toggles.setCoefficientVerificationEnabled(true);
        row(NOW.minusDays(1), null);
        when(verifications.findFirstByUserIdOrderByAcceptedAtDesc(userId)).thenReturn(Optional.empty());

        CoefficientsVerificationDTO r = service.status(userId, NOW);

        assertThat(r.active()).isTrue();
        assertThat(r.status()).isNull();
        assertThat(r.id()).isNull();
    }

    @Test
    void flagOffIgnoresRecords() {
        row(NOW.minusDays(1), null);

        assertThat(service.status(userId, NOW).active()).isTrue();
        verifyNoInteractions(verifications);
    }
}
