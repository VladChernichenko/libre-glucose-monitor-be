package che.glucosemonitorbe.service.nutrition.catalog;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null"})
class FoodCatalogSchemaIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired private JdbcTemplate jdbc;

    private long count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Long.class);
    }

    @Test
    void seedIsMigrated() {
        assertThat(count("food")).isEqualTo(172);
        assertThat(count("food_nutrient")).isEqualTo(172);
        assertThat(count("food_alias")).isEqualTo(187);
        // 17 legacy zero-carb foods have a NULL gi; they get no food_gi row
        assertThat(count("food_gi")).isEqualTo(155);
        assertThat(jdbc.queryForObject("select count(*) from food_gi where kind <> 'legacy'", Long.class)).isZero();
        assertThat(jdbc.queryForObject("""
                select n.carbs_100g from food_alias a join food_nutrient n on n.food_id = a.food_id
                where a.alias = 'grape'""", Double.class)).isEqualTo(18.0);
    }

    @Test
    void newFoodsGetIdsAboveSeed() {
        Long id = jdbc.queryForObject(
                "insert into food(canonical_name, typical_serving_g) values ('zz-id-probe', 1) returning id",
                Long.class);
        assertThat(id).isGreaterThanOrEqualTo(1000);
        jdbc.update("delete from food where id = ?", id);
    }

    @Test
    void giOutOfRangeRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "insert into food_gi(food_id, gi, gi_source, kind) values (1, 0, 'x', 'legacy')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
