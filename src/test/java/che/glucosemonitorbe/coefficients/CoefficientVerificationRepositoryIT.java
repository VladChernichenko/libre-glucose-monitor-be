package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.HypoEvent;
import che.glucosemonitorbe.entity.HypoEvent.State;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.HypoEventRepository;
import che.glucosemonitorbe.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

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
    @Autowired private CgmReadingRepository cgmRepository;
    @Autowired private JdbcTemplate jdbc;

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
    void hypoEventsOfEveryStateAreReadInOrderWithinTheRange() {
        LocalDateTime from = LocalDateTime.of(2026, 12, 1, 12, 0);
        // Saved newest first; detected_at is stamped on insert, so it is moved afterwards.
        for (int hours : new int[]{5, 4, 3, 2, 1, 0, -1}) {
            State state = State.values()[Math.abs(hours) % State.values().length];
            UUID id = hypoRepository.save(HypoEvent.builder()
                    .userId(userId).triggerGlucoseMmol(3.4).state(state).build()).getId();
            jdbc.update("update hypo_events set detected_at = ? where id = ?", from.plusHours(hours), id);
        }

        List<HypoEvent> read = hypoRepository.findByUserIdAndDetectedAtBetweenOrderByDetectedAtAsc(
                userId, from, from.plusHours(4));

        assertEquals(List.of(from, from.plusHours(1), from.plusHours(2), from.plusHours(3), from.plusHours(4)),
                read.stream().map(HypoEvent::getDetectedAt).toList());
        assertEquals(Set.of(State.values()), read.stream().map(HypoEvent::getState).collect(Collectors.toSet()));
    }

    /** Set by the database alone, so replays can tell when a reading became known. */
    @Test
    void cgmReadingCarriesTheTimeItWasStored() {
        Instant before = Instant.now().minusSeconds(60);
        UUID id = cgmRepository.save(CgmReading.builder().userId(userId).sgv(120)
                .dataSource(CgmReading.DataSource.LIBRE_LINK_UP).dateTimestamp(1_000L).build()).getId();

        Instant stored = cgmRepository.findById(id).orElseThrow().getCreatedAt();

        assertTrue(stored.isAfter(before) && stored.isBefore(Instant.now().plusSeconds(60)), "stored " + stored);
    }
}
