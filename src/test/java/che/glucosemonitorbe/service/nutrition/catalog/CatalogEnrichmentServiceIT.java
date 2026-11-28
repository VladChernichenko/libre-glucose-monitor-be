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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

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
                "select count(*) from food where canonical_name = 'quinoa, cooked'", Long.class)).isEqualTo(1L);
        assertThat(b.foodId()).isEqualTo(a.foodId());
        assertThat(c.foodId()).isEqualTo(a.foodId());
        assertThat(catalog.find("quinoa").carbs100g()).isEqualTo(21.3);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_nutrient where food_id = ?", Long.class, a.foodId())).isEqualTo(1L);
    }

    @Test
    void concurrentEnrichmentsOfTheSameNewFoodHitTheConflictPath() throws Exception {
        when(usda.enabled()).thenReturn(true);
        CyclicBarrier bothInside = new CyclicBarrier(2);
        when(usda.searchGeneric(any(), any())).thenAnswer(inv -> {
            bothInside.await(5, TimeUnit.SECONDS); // both callers passed the catalog miss
            return Optional.of(new UsdaFood(170490, "Teff, uncooked", "grain",
                    new NutrientValues(73.1, 8.0, 13.3, 2.4, 367)));
        });
        Deadline deadline = Deadline.in(Duration.ofSeconds(20));

        var first = CompletableFuture.supplyAsync(() -> service.enrich("teff", deadline));
        var second = CompletableFuture.supplyAsync(() -> service.enrich("teffs", deadline));
        long id = first.get(20, TimeUnit.SECONDS).orElseThrow().foodId();
        assertThat(second.get(20, TimeUnit.SECONDS).orElseThrow().foodId()).isEqualTo(id);

        assertThat(jdbc.queryForObject(
                "select count(*) from food where canonical_name = 'teff, uncooked'", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_nutrient where food_id = ? and source = 'usda-fdc'", Long.class, id))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_alias where food_id = ? and alias in ('teff', 'teffs')", Long.class, id))
                .isEqualTo(2L);
    }

    @Test
    void usdaRiceVariantDoesNotOverrideTheSeededRice() {
        double riceCarbs = catalog.find("rice").carbs100g();
        long riceId = catalog.find("rice").foodId();
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(new UsdaFood(169704,
                "Rice, brown, long-grain, cooked", "grain", new NutrientValues(23.0, 1.8, 2.7, 1.0, 112))));

        FoodCatalog.Match created = service.enrich("paddy", Deadline.in(Duration.ofSeconds(10))).orElseThrow();

        assertThat(created.foodId()).isNotEqualTo(riceId);
        assertThat(catalog.find("rice").carbs100g()).isEqualTo(riceCarbs);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_nutrient where food_id = ?", Long.class, riceId)).isEqualTo(1L);
    }
}
