package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.repository.BasalSuggestionStateRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.IsfMealWindowSuggestionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

/** The basal suggestion on real transactions: its table, and a failure that must stay its own. */
@SpringBootTest(properties = {"app.features.digital-twin-enabled=true",
        "app.features.coefficient-verification-enabled=true", "app.features.twin-proposals-enabled=true"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class BasalSuggestionIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired private BasalSuggestionService service;
    @Autowired private IsfMealWindowSuggestionService isfService;
    @Autowired private BasalSuggestionStateRepository stateRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private NoteRepository noteRepository;

    private UUID userId;

    @BeforeEach
    void setUp() {
        stateRepository.deleteAll();
        userRepository.deleteAll();
        userId = userRepository.save(User.builder()
                .username("basal").email("basal@example.com").password("hash").fullName("basal")
                .role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true)
                .build()).getId();
    }

    @Test
    void dismissHidesANewUsersProgress() {
        assertThat(service.getSuggestion(userId).show()).isTrue();
        assertThat(isfService.getSuggestion(userId).getSuppressReason()).isEqualTo("basal_first");

        service.dismiss(userId);

        assertThat(stateRepository.findById(userId).orElseThrow().getLastActionAt()).isNotNull();
        assertThat(service.getSuggestion(userId).show()).isFalse();
        assertThatThrownBy(() -> service.dismiss(userId)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFailureInsideBasalLeavesTheIsfSuggestionWorking() {
        doThrow(new DataAccessResourceFailureException("boom"))
                .when(noteRepository).findByUserIdAndTimestampBetween(any(), any(), any());

        assertThat(isfService.getSuggestion(userId).getSuppressReason()).isEqualTo("basal_first");
    }

    @Test
    void aFailedStatementInsideBasalDoesNotAbortTheOuterTransaction() {
        doAnswer(i -> jdbc.queryForList("SELECT * FROM no_such_table"))
                .when(noteRepository).findByUserIdAndTimestampBetween(any(), any(), any());

        assertThat(isfService.getSuggestion(userId).getSuppressReason()).isEqualTo("basal_first");
    }
}
