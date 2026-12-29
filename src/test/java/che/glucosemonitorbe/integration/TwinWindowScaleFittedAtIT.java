package che.glucosemonitorbe.integration;

import static org.assertj.core.api.Assertions.assertThat;

import che.glucosemonitorbe.TestPostgres;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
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

/**
 * Window rows are used only when their {@code fitted_at} equals the twin's, so the two columns of the
 * Flyway schema must hold one instant the same way.
 */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class TwinWindowScaleFittedAtIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE)
            .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired private UserRepository users;
    @Autowired private UserDigitalTwinRepository twins;
    @Autowired private TwinWindowScaleRepository windowScales;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void rowsMatchTheTwinsFittedAtAfterARoundTrip() {
        UUID userId = users.save(User.builder()
                .username("fitted").email("fitted@example.com").password("hash").fullName("fitted")
                .role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true)
                .build()).getId();
        // Finer than the column, as a clock may be.
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 3, 0, 0, 123_456_789);

        twins.save(UserDigitalTwin.builder().userId(userId).applied(true).fittedAt(now).build());
        windowScales.replace(userId, List.of(TwinWindowScale.builder()
                .userId(userId).mealWindow(MealWindow.LUNCH).isfScale(1.1).isfEvents(3).fittedAt(now).build()));

        LocalDateTime twinFittedAt = twins.findByUserId(userId).orElseThrow().getFittedAt();
        assertThat(windowScales.findByUserId(userId)).extracting(TwinWindowScale::getFittedAt)
                .containsExactly(twinFittedAt);
        assertThat(jdbc.queryForList("SELECT data_type FROM information_schema.columns "
                + "WHERE column_name = 'fitted_at' AND table_name IN ('user_digital_twin', 'twin_window_scales')",
                String.class)).containsExactly("timestamp with time zone", "timestamp with time zone");
    }
}
