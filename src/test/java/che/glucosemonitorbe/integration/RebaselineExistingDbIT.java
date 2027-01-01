package che.glucosemonitorbe.integration;

import static org.assertj.core.api.Assertions.assertThat;

import che.glucosemonitorbe.TestPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The rebaseline runbook on an existing database: a database built by the old chain V1-V32 (fixture
 * {@code db/pre-rebaseline}, byte for byte the files main had before the rebaseline) keeps its data
 * when scripts/rebaseline-existing-db.sql has run on it and this build starts on it. Flyway then baselines it at
 * V2 ({@code spring.flyway.baseline-version}), runs nothing, and Hibernate validates the entities.
 */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=2",
        "spring.flyway.locations=classpath:db/migration"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@SuppressWarnings({"resource", "null"})
class RebaselineExistingDbIT {

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE)
            .withDatabaseName("existingdb").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void prepareExistingDatabase(DynamicPropertyRegistry registry) throws Exception {
        postgres.start();
        // 1. the database as the old chain left it, with a user and a note in it
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/pre-rebaseline").load().migrate();
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement st = c.createStatement()) {
            st.execute("INSERT INTO users (id, username, email, password, full_name, role, enabled, "
                    + "account_non_expired, account_non_locked, credentials_non_expired) VALUES "
                    + "('22222222-2222-2222-2222-222222222222', 'existing', 'existing@example.com', 'x', "
                    + "'Existing', 'USER', true, true, true, true)");
            st.execute("INSERT INTO notes (id, user_id, timestamp, carbs, insulin, meal) VALUES "
                    + "(gen_random_uuid(), '22222222-2222-2222-2222-222222222222', now(), 40, 3, 'Lunch')");
        }
        // 2. the runbook script: drop what the cleanup removed, keep the old history under another name
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement st = c.createStatement()) {
            st.execute(Files.readString(Path.of("scripts/rebaseline-existing-db.sql")));
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired private JdbcTemplate jdbc;

    @Test
    @DisplayName("old V1-V32 database + renamed history: baselined at V2, nothing re-run, data kept, entities validate")
    void existingDatabaseIsBaselined() {
        assertThat(jdbc.queryForList(
                "SELECT type || ':' || version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("BASELINE:2");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notes", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM insulin_catalog", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history_pre_rebaseline", Integer.class)).isEqualTo(32);
        assertThat(jdbc.queryForObject("SELECT to_regclass('ai_analysis_trace') IS NULL", Boolean.class)).isTrue();
    }
}
