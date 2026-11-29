package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService.Deadline;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFood;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CatalogEnrichmentServiceTest {

    private static final NutrientValues QUINOA_N = new NutrientValues(21.3, 2.8, 4.4, 1.9, 120);
    private static final UsdaFood QUINOA = new UsdaFood(168917, "Quinoa, cooked", "grain", QUINOA_N);

    private FoodCatalog catalog;
    private FoodCatalogRepository repo;
    private UsdaFdcClient usda;
    private CatalogEnrichmentService service;

    @BeforeEach
    void setUp() {
        catalog = mock(FoodCatalog.class);
        repo = mock(FoodCatalogRepository.class);
        usda = mock(UsdaFdcClient.class);
        when(usda.enabled()).thenReturn(true);
        when(catalog.all()).thenReturn(List.of());
        service = new CatalogEnrichmentService(catalog, repo, usda, mock(PlatformTransactionManager.class));
    }

    private static FoodCatalog.Match match(long id, String name, Double gi) {
        return new FoodCatalog.Match(id, name, "grain", 21.3, 2.8, 4.4, 1.9, 120, gi,
                gi == null ? null : "measured", "sydney", null, null, 100);
    }

    @Test
    void catalogHitNeverCallsTheClient() {
        FoodCatalog.Match known = match(1, "rice", 70.0);
        when(catalog.findExact("rice")).thenReturn(known);

        assertThat(service.enrich("rice", Deadline.in(Duration.ofSeconds(3)))).contains(known);

        verifyNoInteractions(usda, repo);
    }

    @Test
    void aPartOfTheNameHitStillAsksUsda() {
        when(catalog.find("dried apricots")).thenReturn(match(1, "apricot", 70.0));
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(java.util.Optional.empty());

        service.enrich("dried apricots", Deadline.in(Duration.ofSeconds(3)));

        verify(usda).searchGeneric(eq("dried apricots"), any());
    }

    @Test
    void usdaHitWritesFoodNutrientAliasAndBorrowedGiThenReloads() {
        FoodCatalog.Match donor = match(7, "quinoa porridge", 55.0);
        FoodCatalog.Match created = match(42, "quinoa", 55.0);
        when(catalog.all()).thenReturn(List.of(donor));
        when(usda.searchGeneric(eq("Quinoas"), any())).thenReturn(Optional.of(QUINOA));
        when(repo.insertFood("quinoa, cooked", "Quinoas", "grain", 100)).thenReturn(42L);
        when(catalog.byFoodId(42)).thenReturn(Optional.of(created));

        assertThat(service.enrich("Quinoas", Deadline.in(Duration.ofSeconds(3)))).contains(created);

        InOrder order = inOrder(repo, catalog);
        order.verify(repo).insertFood("quinoa, cooked", "Quinoas", "grain", 100);
        order.verify(repo).insertNutrient(42, QUINOA_N, "usda-fdc", "168917", 10);
        order.verify(repo).addAlias("Quinoas", 42);
        order.verify(repo).insertGi(42, 55.0, "borrowed-from:7", "168917", "borrowed", 7L);
        order.verify(catalog).reload();
    }

    @Test
    void brownRiceBecomesItsOwnFoodNotTheExistingRice() {
        UsdaFood brown = new UsdaFood(169704, "Rice, brown, long-grain, cooked", "grain", QUINOA_N);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(brown));
        when(repo.insertFood(any(), any(), any(), anyDouble())).thenReturn(43L);

        service.enrich("brown rice", Deadline.in(Duration.ofSeconds(3)));

        verify(repo).insertFood("rice, brown, long-grain, cooked", "brown rice", "grain", 100);
        verify(repo, never()).insertFood(eq("rice"), any(), any(), anyDouble());
    }

    @Test
    void donorThatIsTheFoodItselfGivesNoGiRow() {
        when(catalog.all()).thenReturn(List.of(match(42, "quinoa, cooked", 55.0)));
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(QUINOA));
        when(repo.insertFood(any(), any(), any(), anyDouble())).thenReturn(42L);

        service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)));

        verify(repo, never()).insertGi(anyLong(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    void foodThatAlreadyHasGiGetsNoBorrowedRow() {
        when(catalog.all()).thenReturn(List.of(match(7, "quinoa porridge", 55.0)));
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(QUINOA));
        when(repo.insertFood(any(), any(), any(), anyDouble())).thenReturn(42L);
        when(repo.hasGi(42)).thenReturn(true);

        service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)));

        verify(repo, never()).insertGi(anyLong(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    void reloadFailureAfterCommitIsNotRecordedAsAMiss() {
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.of(QUINOA));
        when(repo.insertFood(any(), any(), any(), anyDouble())).thenReturn(42L);
        doThrow(new IllegalStateException("db down")).when(catalog).reload();

        assertThat(service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)))).isEmpty();

        verify(repo, never()).recordMiss(any());
    }

    @Test
    void longNamesAreTruncatedBeforeRecordingTheMiss() {
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.empty());

        service.enrich("x".repeat(500), Deadline.in(Duration.ofSeconds(3)));

        verify(repo).recordMiss("x".repeat(200));
    }

    @Test
    void noDonorMeansNoGiRow() {
        when(usda.searchGeneric(eq("quinoa"), any())).thenReturn(Optional.of(QUINOA));
        when(repo.insertFood(any(), any(), any(), anyDouble())).thenReturn(42L);

        service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)));

        verify(repo, never()).insertGi(anyLong(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    void passedDeadlineSkipsTheClientAndRecordsAnUntriedMiss() {
        assertThat(service.enrich("quinoa", Deadline.in(Duration.ofSeconds(-1)))).isEmpty();

        verify(usda, never()).searchGeneric(any(), any());
        verify(repo).recordUntriedMiss("quinoa");
        verify(repo, never()).recordMiss(any());
    }

    @Test
    void disabledClientRecordsAnUntriedMiss() {
        when(usda.enabled()).thenReturn(false);

        assertThat(service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)))).isEmpty();

        verify(usda, never()).searchGeneric(any(), any());
        verify(repo).recordUntriedMiss("quinoa");
        verify(repo, never()).recordMiss(any());
    }

    @Test
    void unexpectedFailureIsSwallowed() {
        when(catalog.find(any())).thenThrow(new IllegalStateException("index broken"));

        assertThat(service.enrich("quinoa", Deadline.in(Duration.ofSeconds(3)))).isEmpty();
    }

    @Test
    void noUsdaHitRecordsTheMiss() {
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.empty());

        assertThat(service.enrich("zzz", Deadline.in(Duration.ofSeconds(3)))).isEmpty();

        verify(repo).recordMiss("zzz");
        verify(catalog, never()).reload();
    }

    @Test
    void clientThatNeverAnswersIsCutOffAtTheDeadline() {
        when(usda.searchGeneric(any(), any())).thenAnswer(inv -> {
            Thread.sleep(60_000);
            return Optional.empty();
        });
        long start = System.nanoTime();

        assertThat(service.enrich("quinoa", Deadline.in(Duration.ofMillis(300)))).isEmpty();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        verify(repo).recordMiss("quinoa");
    }
}
