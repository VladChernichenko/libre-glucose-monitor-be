package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
class FoodCatalogRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired private FoodCatalogRepository repo;
    @Autowired private FoodCatalog catalog;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void loadAllReturnsOneRowPerAlias() {
        assertThat(repo.loadAll().stream().filter(r -> r.foodId() < 1000)).hasSize(187);
    }

    @Test
    void zeroCarbFoodsWithoutGiStillLoad() {
        assertThat(repo.loadAll()).anyMatch(r -> r.gi() == null);
        assertThat(catalog.find("grapes").carbs100g()).isEqualTo(18.0);
    }

    @Test
    void insertFoodIsIdempotentAndReloadExposesNewFood() {
        long id = repo.insertFood("quinoa", "Quinoa", "grain", 150);
        assertThat(repo.insertFood("quinoa", "Quinoa", "grain", 150)).isEqualTo(id);
        repo.insertNutrient(id, new NutrientValues(21.3, 2.8, 4.4, 1.9, 120), "usda", "168917", 10);
        repo.insertGi(id, 53, "sydney", "q1", "measured", null);
        repo.insertGi(id, 53, "sydney", "q1", "measured", null);
        assertThat(jdbc.queryForObject("select count(*) from food_gi where food_id = ?", Long.class, id))
                .isEqualTo(1L);
        assertThatThrownBy(() -> repo.insertGi(id, 53, "sydney", " ", "measured", null))
                .hasRootCauseInstanceOf(IllegalArgumentException.class); // @Repository wraps it
        repo.addAlias("  Red Quinoa ", id);

        catalog.reload();

        assertThat(catalog.find("quinoa").carbs100g()).isEqualTo(21.3);
        assertThat(catalog.find("red quinoa").foodId()).isEqualTo(id);
        assertThat(catalog.find("quinoa").gi()).isEqualTo(53.0);
    }

    @Test
    void recordMissCountsAttemptsAndResolveMissClosesIt() {
        repo.recordMiss("  Dragonfruit ");
        assertThat(attempts("dragonfruit")).isEqualTo(1);
        repo.recordMiss("dragonfruit");
        assertThat(attempts("dragonfruit")).isEqualTo(2);

        long id = repo.insertFood("dragonfruit", "dragonfruit", "fruit", 100);
        repo.resolveMiss("Dragonfruit", id);

        assertThat(jdbc.queryForObject("select resolved_food_id from food_lookup_miss where name = 'dragonfruit'",
                Long.class)).isEqualTo(id);
    }

    @Test
    void pendingMissesRespectMaxAttemptsLimitAndOrder() {
        jdbc.update("delete from food_lookup_miss");
        repo.recordMiss("pm-a");
        repo.recordMiss("pm-b");
        repo.recordMiss("pm-c");
        repo.recordMiss("pm-d");
        repo.recordMiss("pm-a");
        repo.recordMiss("pm-a"); // attempts 3, newest last_tried
        long id = repo.insertFood("pm-d", "pm-d", "x", 100);
        repo.resolveMiss("pm-d", id);

        assertThat(repo.pendingMisses(3, 10)).containsExactly("pm-b", "pm-c");
        assertThat(repo.pendingMisses(4, 10)).containsExactly("pm-b", "pm-c", "pm-a");
        assertThat(repo.pendingMisses(3, 1)).containsExactly("pm-b");
    }

    @Test
    void replaceBorrowedGiSwapsTheDonor() {
        long food = repo.insertFood("rbg-food", "rbg-food", "x", 100);
        long donorA = repo.insertFood("rbg-donor-a", "rbg-donor-a", "x", 100);
        long donorB = repo.insertFood("rbg-donor-b", "rbg-donor-b", "x", 100);
        repo.insertGi(food, 40, "borrowed-from:" + donorA, "ref", "borrowed", donorA);

        repo.replaceBorrowedGi(food, 60, donorB);

        var rows = jdbc.queryForList("select gi, borrowed_from_food_id from food_gi where food_id = ?", food);
        assertThat(rows).hasSize(1);
        assertThat(((Number) rows.get(0).get("gi")).doubleValue()).isEqualTo(60.0);
        assertThat(((Number) rows.get(0).get("borrowed_from_food_id")).longValue()).isEqualTo(donorB);
        assertThat(repo.hasGi(food)).isTrue();
    }

    private int attempts(String name) {
        return jdbc.queryForObject("select attempts from food_lookup_miss where name = ?", Integer.class, name);
    }
}
