package che.glucosemonitorbe.integration;

import static org.assertj.core.api.Assertions.assertThat;

import che.glucosemonitorbe.TestPostgres;
import org.junit.jupiter.api.DisplayName;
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
 * An empty database gets V1 (schema) and V2 (reference data), and Hibernate {@code ddl-auto: validate}
 * accepts every entity against it, exactly as production starts.
 */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class FreshDatabaseMigrationIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(TestPostgres.IMAGE)
            .withDatabaseName("freshdb").withUsername("test").withPassword("test");

    @Autowired private JdbcTemplate jdbc;

    @Test
    @DisplayName("empty database: V1 + V2 run, entities validate, reference data and sequences are in place")
    void freshDatabaseMigratesAndValidates() {
        assertThat(jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .containsExactly("1", "2");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM insulin_catalog", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM glycemic_response_patterns", Integer.class)).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM clinical_knowledge_chunk", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM food", Integer.class)).isEqualTo(198);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM food_alias", Integer.class)).isEqualTo(274);
        // the identity sequence continues past the seeded ids
        Long next = jdbc.queryForObject(
                "INSERT INTO food (canonical_name, typical_serving_g) VALUES ('rebaseline probe', 100) RETURNING id", Long.class);
        assertThat(next).isGreaterThan(1025L);
    }
}
