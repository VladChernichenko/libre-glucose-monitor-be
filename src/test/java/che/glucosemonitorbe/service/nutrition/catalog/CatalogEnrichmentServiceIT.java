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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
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
    @Autowired private PlatformTransactionManager txManager;
    @MockitoSpyBean private FoodCatalogRepository repo;

    private static final String MARKER = "insert into food_lookup_miss (name, attempts) values (?, 0)";

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    @Test
    void outerRollbackKeepsTheCommittedEnrichmentAndThrowsNothing() {
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(new UsdaFood(169703,
                "Millet, cooked", "grain", new NutrientValues(23.7, 1.3, 3.5, 1.0, 119))));
        TransactionTemplate outer = new TransactionTemplate(txManager);

        outer.executeWithoutResult(status -> {
            jdbc.update(MARKER, "outer-note-rollback"); // the note's own work
            assertThat(service.enrich("millet", Deadline.in(Duration.ofSeconds(10)))).isPresent();
            status.setRollbackOnly();
        });

        assertThat(count("select count(*) from food_lookup_miss where name = 'outer-note-rollback'")).isZero();
        assertThat(count("select count(*) from food where canonical_name = 'millet, cooked'")).isEqualTo(1L);
        assertThat(catalog.find("millet")).isNotNull();
    }

    @Test
    void failedWriteDoesNotPoisonTheOuterTransaction() {
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(new UsdaFood(170000,
                "Sorghum grain, cooked", "grain", new NutrientValues(23.0, 1.9, 3.5, 1.0, 110))));
        doAnswer(inv -> {
            jdbc.update("insert into no_such_table values (1)"); // a real Postgres error
            return null;
        }).when(repo).insertNutrient(anyLong(), any(), eq("usda-fdc"), any(), anyInt());
        TransactionTemplate outer = new TransactionTemplate(txManager);
        try {
            outer.executeWithoutResult(status -> {
                jdbc.update(MARKER, "outer-note-commit");
                assertThat(service.enrich("sorghum", Deadline.in(Duration.ofSeconds(10)))).isEmpty();
                // the note's connection must still be usable after the failed enrichment
                jdbc.update("update food_lookup_miss set attempts = 0 where name = 'outer-note-commit'");
            });
        } finally {
            reset(repo);
        }

        assertThat(count("select count(*) from food_lookup_miss where name = 'outer-note-commit'")).isEqualTo(1L);
        assertThat(count("select count(*) from food where canonical_name = 'sorghum grain, cooked'")).isZero();
        assertThat(count("select attempts from food_lookup_miss where name = 'sorghum'")).isEqualTo(1L);
    }

    @Test
    void disabledUsdaRecordsTheMissWithoutCountingAnAttempt() {
        when(usda.enabled()).thenReturn(false);

        service.enrich("rambutan", Deadline.in(Duration.ofSeconds(3)));
        service.enrich("rambutan", Deadline.in(Duration.ofSeconds(3)));

        assertThat(count("select attempts from food_lookup_miss where name = 'rambutan'")).isZero();
    }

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
