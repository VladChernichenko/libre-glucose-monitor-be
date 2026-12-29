package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.UserSettingsService;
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

/** A decision is one transaction: the closed record and the settings change together or not at all. */
@SpringBootTest(properties = "app.features.coefficient-verification-enabled=true")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class CoefficientDecisionIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired private CoefficientDecisionService service;
    @Autowired private CoefficientVerificationRepository repository;
    @Autowired private UserSettingsRepository settingsRepository;
    @Autowired private UserSettingsService userSettingsService;
    @Autowired private UserRepository userRepository;

    private UUID userId;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        settingsRepository.deleteAll();
        userRepository.deleteAll();
        User user = User.builder()
                .username("decider").email("decider@example.com").password("hash").fullName("decider")
                .role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true)
                .build();
        userId = userRepository.save(user).getId();
        UserSettings settings = new UserSettings(userId);
        settings.setIsfBreakfast(2.8);
        settingsRepository.save(settings);
    }

    private UUID awaiting(Double previousCsf) {
        LocalDateTime accepted = LocalDateTime.of(2026, 12, 1, 12, 0);
        return repository.save(CoefficientVerification.builder()
                .userId(userId).acceptedAt(accepted).verifiedUntil(accepted.plusDays(3))
                .previous(new CoefficientSet(null, 2.1, null, null, previousCsf, null, null, null))
                .applied(new CoefficientSet(2.8, null, null, null, 2.0, 2.0, 2.0, 2.0))
                .status(Status.AWAITING_DECISION).build()).getId();
    }

    @Test
    void restoreWritesTheSetAndClosesTheRecord() {
        UUID id = awaiting(2.5);
        assertEquals(2.8, userSettingsService.getUserSettings(userId).getIsfBreakfast());

        service.restore(userId);

        assertEquals(Status.CLOSED_RESTORED, repository.findById(id).orElseThrow().getStatus());
        assertEquals(2.8, userSettingsService.getUserSettings(userId).getIsfBreakfast());
        assertNull(userSettingsService.getUserSettings(userId).getCsfLunch());
        assertEquals(2.5, userSettingsService.getUserSettings(userId).getCsfBreakfast());
    }

    @Test
    void failedSettingsWriteLeavesTheRecordAwaiting() {
        // 99 breaks the CHECK on user_settings.csf_breakfast; the record's own columns have none.
        UUID id = awaiting(99.0);

        assertThrows(RuntimeException.class, () -> service.restore(userId));

        CoefficientVerification read = repository.findById(id).orElseThrow();
        assertEquals(Status.AWAITING_DECISION, read.getStatus());
        assertNull(read.getClosedAt());
        assertEquals(2.8, settingsRepository.findByUserId(userId).orElseThrow().getIsfBreakfast());
    }
}
