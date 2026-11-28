package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService.Deadline;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFood;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null"})
class CatalogEnrichmentServiceIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @MockitoBean private UsdaFdcClient usda;
    @Autowired private CatalogEnrichmentService service;
    @Autowired private FoodCatalog catalog;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void sameNewFoodInDifferentFormsIsOneFood() {
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(new UsdaFood(168917,
                "Quinoa, cooked", "grain", new NutrientValues(21.3, 2.8, 4.4, 1.9, 120))));

        Deadline deadline = Deadline.in(Duration.ofSeconds(10));
        FoodCatalog.Match a = service.enrich("Quinoa", deadline).orElseThrow();
        FoodCatalog.Match b = service.enrich("quinoas", deadline).orElseThrow();
        FoodCatalog.Match c = service.enrich("quinoa ", deadline).orElseThrow();

        assertThat(jdbc.queryForObject(
                "select count(*) from food where canonical_name = 'quinoa'", Long.class)).isEqualTo(1L);
        assertThat(b.foodId()).isEqualTo(a.foodId());
        assertThat(c.foodId()).isEqualTo(a.foodId());
        assertThat(catalog.find("quinoa").carbs100g()).isEqualTo(21.3);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_nutrient where food_id = ?", Long.class, a.foodId())).isEqualTo(1L);
    }
}
