package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService.Deadline;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CatalogEnrichmentJobTest {

    private CatalogEnrichmentService enrichment;
    private FoodCatalogRepository repo;
    private FoodCatalog catalog;
    private UsdaFdcClient usda;
    private CatalogEnrichmentJob job;

    @BeforeEach
    void setUp() {
        enrichment = mock(CatalogEnrichmentService.class);
        repo = mock(FoodCatalogRepository.class);
        catalog = mock(FoodCatalog.class);
        usda = mock(UsdaFdcClient.class);
        when(usda.enabled()).thenReturn(true);
        job = new CatalogEnrichmentJob(enrichment, repo, catalog, usda);
    }

    private static Match m(long id, String name, Double gi, String kind, String from) {
        return new Match(id, name, "vegetable", 10, 1, 1, 1, 50, gi, kind, "src", from, null, 100);
    }

    @Test
    void retriesPendingMissesAndCountsSuccesses() {
        when(repo.pendingMisses(5, 200)).thenReturn(List.of("quinoa", "kale"));
        when(enrichment.enrich(eq("quinoa"), any(Deadline.class)))
                .thenReturn(Optional.of(m(1, "quinoa", null, null, null)));
        when(enrichment.enrich(eq("kale"), any(Deadline.class))).thenReturn(Optional.empty());

        assertEquals(1, job.retryMisses());
        verify(repo).resolveMiss("quinoa", 1L);
        verify(repo, never()).resolveMiss(eq("kale"), anyLong());
        verify(enrichment).enrich(eq("quinoa"), any(Deadline.class));
        verify(enrichment).enrich(eq("kale"), any(Deadline.class));
    }

    @Test
    void oneFailingNameDoesNotStopTheRun() {
        when(repo.pendingMisses(5, 200)).thenReturn(List.of("a", "b"));
        when(enrichment.enrich(eq("a"), any(Deadline.class))).thenThrow(new RuntimeException("boom"));
        when(enrichment.enrich(eq("b"), any(Deadline.class)))
                .thenReturn(Optional.of(m(2, "b", null, null, null)));
        assertEquals(1, job.retryMisses());
    }

    @Test
    void retryIsSkippedWhenUsdaDisabled() {
        when(usda.enabled()).thenReturn(false);
        assertEquals(0, job.retryMisses());
        verifyNoInteractions(repo, enrichment);
    }

    @Test
    void borrowedGiMovesToImprovedDonor() {
        Match food = m(10, "carrot boiled", 30.0, "borrowed", "carrot old");
        Match newDonor = m(2, "carrot", 39.0, "legacy", null);
        when(catalog.all()).thenReturn(List.of(food, newDonor, m(3, "carrot old", 45.0, "measured", null)));
        // carrot old has a lower score than carrot (exact token match beats extra token)
        assertEquals(1, job.upgradeBorrowedGi());
        verify(repo).replaceBorrowedGi(10L, 39.0, 2L);
        verify(catalog).reload();
    }

    @Test
    void llmEstimatedGiGivesWayToABorrowedOne() {
        Match food = m(10, "carrot boiled", 60.0, "estimated", null);
        when(catalog.all()).thenReturn(List.of(food, m(2, "carrot", 39.0, "legacy", null)));
        assertEquals(1, job.upgradeBorrowedGi());
        verify(repo).replaceBorrowedGi(10L, 39.0, 2L);
        verify(catalog).reload();
    }

    @Test
    void sameDonorOrNoDonorLeavesRowAlone() {
        Match same = m(10, "carrot boiled", 39.0, "borrowed", "carrot");
        Match noDonor = m(11, "chicken breast", 20.0, "borrowed", "x");
        when(catalog.all()).thenReturn(List.of(same, noDonor, m(2, "carrot", 39.0, "legacy", null)));
        assertEquals(0, job.upgradeBorrowedGi());
        verify(repo, never()).replaceBorrowedGi(anyLong(), anyDouble(), anyLong());
        verify(catalog, never()).reload();
    }

    @Test
    void sameDonorWhoseGiChangedIsCopiedAgain() {
        // a Sydney import replaced the donor's legacy 70 with a measured 52
        Match food = m(10, "carrot boiled", 70.0, "borrowed", "carrot");
        when(catalog.all()).thenReturn(List.of(food, m(2, "carrot", 52.0, "measured", null)));
        assertEquals(1, job.upgradeBorrowedGi());
        verify(repo).replaceBorrowedGi(10L, 52.0, 2L);
        verify(catalog).reload();
    }

    @Test
    void sameDonorWithinEpsilonIsLeftAlone() {
        Match food = m(10, "carrot boiled", 39.0, "borrowed", "carrot");
        when(catalog.all()).thenReturn(List.of(food, m(2, "carrot", 39.04, "legacy", null)));
        assertEquals(0, job.upgradeBorrowedGi());
        verify(repo, never()).replaceBorrowedGi(anyLong(), anyDouble(), anyLong());
    }

    @Test
    void runNightlyNeverThrows() {
        when(repo.pendingMisses(5, 200)).thenThrow(new RuntimeException("db down"));
        when(catalog.all()).thenThrow(new RuntimeException("db down"));
        assertDoesNotThrow(job::runNightly);
        verify(catalog).all(); // second step still ran after the first threw
    }
}
