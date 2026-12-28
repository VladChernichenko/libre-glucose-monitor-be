package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.HypoEvent;
import che.glucosemonitorbe.entity.HypoEvent.State;
import che.glucosemonitorbe.repository.HypoEventRepository;
import che.glucosemonitorbe.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The queries the evaluator relies on, against a real Postgres. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class CoefficientVerificationRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired private CoefficientVerificationRepository repository;
    @Autowired private HypoEventRepository hypoRepository;
    @Autowired private UserRepository userRepository;

    private UUID userId;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        hypoRepository.deleteAll();
        userRepository.deleteAll();
        User user = User.builder()
                .username("verifier").email("verifier@example.com").password("hash").fullName("verifier")
                .role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true)
                .build();
        userId = userRepository.save(user).getId();
    }

    private CoefficientVerification running() {
        LocalDateTime accepted = LocalDateTime.of(2026, 12, 1, 12, 0);
        return repository.save(CoefficientVerification.builder()
                .userId(userId).acceptedAt(accepted).verifiedUntil(accepted.plusDays(3))
                .previous(CoefficientSet.EMPTY)
                .applied(new CoefficientSet(2.4, null, null, null, null, null, null, null))
                .status(Status.RUNNING).build());
    }

    @Test
    void updateIfRunningWritesTheFindings() {
        CoefficientVerification v = running();
        v.setStatus(Status.CLOSED_KEPT);
        v.setVerdict(Verdict.NOT_ENOUGH_DATA);
        v.setVerifiedUntil(v.getVerifiedUntil().plusDays(4));
        v.setClosedAt(v.getVerifiedUntil());
        v.setComparedPairs(3);
        v.setHypoTriggered(true);
        v.setHypoBefore(1);
        v.setHypoAfter(3);

        assertEquals(1, repository.updateIfRunning(v));

        CoefficientVerification read = repository.findById(v.getId()).orElseThrow();
        assertEquals(Status.CLOSED_KEPT, read.getStatus());
        assertEquals(Verdict.NOT_ENOUGH_DATA, read.getVerdict());
        assertEquals(v.getVerifiedUntil(), read.getVerifiedUntil());
        assertEquals(v.getClosedAt(), read.getClosedAt());
        assertEquals(3, read.getComparedPairs());
        assertTrue(read.isHypoTriggered());
        assertEquals(1, read.getHypoBefore());
        assertEquals(3, read.getHypoAfter());
        assertNull(read.getErrorOldMmol());
        assertEquals(2.4, read.getApplied().isfBreakfast());
    }

    @Test
    void updateIfRunningNeverOverwritesACancel() {
        CoefficientVerification stale = running();
        CoefficientVerification cancelled = repository.findById(stale.getId()).orElseThrow();
        cancelled.setStatus(Status.CANCELLED);
        repository.save(cancelled);
        stale.setStatus(Status.AWAITING_DECISION);
        stale.setVerdict(Verdict.WORSE);

        assertEquals(0, repository.updateIfRunning(stale));

        CoefficientVerification read = repository.findById(stale.getId()).orElseThrow();
        assertEquals(Status.CANCELLED, read.getStatus());
        assertNull(read.getVerdict());
    }

    @Test
    void closeIfAwaitingActsOnceAndOnlyOnAwaiting() {
        CoefficientVerification v = running();
        LocalDateTime closed = LocalDateTime.of(2026, 12, 5, 9, 0);
        assertEquals(0, repository.closeIfAwaiting(v.getId(), Status.CLOSED_RESTORED, closed));

        v.setStatus(Status.AWAITING_DECISION);
        repository.save(v);

        assertEquals(1, repository.closeIfAwaiting(v.getId(), Status.CLOSED_RESTORED, closed));
        assertEquals(0, repository.closeIfAwaiting(v.getId(), Status.CLOSED_KEPT, closed));
        CoefficientVerification read = repository.findById(v.getId()).orElseThrow();
        assertEquals(Status.CLOSED_RESTORED, read.getStatus());
        assertEquals(closed, read.getClosedAt());
    }

    @Test
    void cancelIfOpenNeverOverwritesADecision() {
        CoefficientVerification v = running();
        LocalDateTime closed = LocalDateTime.of(2026, 12, 5, 9, 0);
        v.setStatus(Status.CLOSED_RESTORED);
        repository.save(v);

        assertEquals(0, repository.cancelIfOpen(v.getId(), closed));
        assertEquals(Status.CLOSED_RESTORED, repository.findById(v.getId()).orElseThrow().getStatus());

        for (Status open : new Status[]{Status.RUNNING, Status.AWAITING_DECISION}) {
            v.setStatus(open);
            repository.save(v);
            assertEquals(1, repository.cancelIfOpen(v.getId(), closed));
            assertEquals(Status.CANCELLED, repository.findById(v.getId()).orElseThrow().getStatus());
        }
    }

    @Test
    void hypoCountSkipsDismissed() {
        for (State state : State.values()) {
            hypoRepository.save(HypoEvent.builder().userId(userId).triggerGlucoseMmol(3.4).state(state).build());
        }

        assertEquals(3, hypoRepository.countByUserIdAndStateNotAndDetectedAtBetween(userId, State.DISMISSED,
                LocalDateTime.now().minusHours(1), LocalDateTime.now().plusHours(1)));
    }
}
