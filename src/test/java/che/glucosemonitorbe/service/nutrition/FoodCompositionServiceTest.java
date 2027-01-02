package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.dto.OFFProductDto;
import che.glucosemonitorbe.repository.GlycemicResponsePatternRepository;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogRow;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import che.glucosemonitorbe.service.nutrition.catalog.TestCatalogs;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FoodCompositionServiceTest {

    private FoodCompositionService service() throws Exception {
        return service(null);
    }

    private FoodCompositionService service(OpenFoodFactsService off) throws Exception {
        FoodCatalog catalog = TestCatalogs.fromLegacySeed();
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        return new FoodCompositionService(catalog, new GlycemicPatternMatchingService(repo), off);
    }

    private static OFFProductDto packagedBar() {
        OFFProductDto p = new OFFProductDto();
        p.setProductName("Protein Bar XYZ");
        p.setBarcode("3017620425035");
        p.setServingQuantityG(50.0);
        OFFProductDto.Nutriments n = new OFFProductDto.Nutriments();
        n.setCarbohydrates100g(40.0);
        n.setFiber100g(5.0);
        n.setProteins100g(20.0);
        n.setFat100g(10.0);
        n.setEnergyKcal100g(300.0);
        p.setNutriments(n);
        p.setCategoriesTags(List.of("en:protein-bars"));
        return p;
    }

    @Test
    void juicePortionUsesCatalogGiAndComputesLoad() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(new FoodPortion("juice", 200)));
        // USDA orange juice ~10.4 g/100 g → 20.8 g in 200 g; GL = GI×(carbs−fiber)/100.
        assertEquals(20.8, snap.getTotalCarbs(), 0.1);
        assertEquals(50.0, snap.getEstimatedGi(), 0.1);
        assertEquals(10.3, snap.getGlycemicLoad(), 0.2);
        assertEquals(Boolean.FALSE, snap.getMassEstimated());
    }

    @Test
    void orangeJuiceAliasMatchesSameRow() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(new FoodPortion("orange juice", 200)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertEquals(20.8, snap.getTotalCarbs(), 0.1);
    }

    @Test
    void compoundVisionLabelUsesPrimaryCatalogFoodNotOff() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        when(off.searchProducts(anyString(), anyInt())).thenReturn(List.of(packagedBar()));
        when(off.toNutritionSnapshot(any(), anyDouble())).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS")
                .totalCarbs(400.0)
                .build());

        NutritionSnapshot snap = service(off).compose(null, List.of(
                new FoodPortion("barley with fried onions and meat", 250)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertEquals(70.5, snap.getTotalCarbs(), 0.5); // 28.2 g/100 g × 2.5
        verify(off, never()).searchProducts(anyString(), anyInt());
    }

    @Test
    void pluralGrapesUsesCatalogNotOffJunk() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        // If plural matching fails, OFF would invent ~94 g/100 g (141 g for 150 g).
        when(off.searchProducts(anyString(), anyInt())).thenReturn(List.of(packagedBar()));
        when(off.toNutritionSnapshot(any(), anyDouble())).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS")
                .totalCarbs(141.2)
                .fiber(4.0)
                .protein(0.0)
                .fat(0.0)
                .estimatedGi(50.0)
                .build());

        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("grapes", 150)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertEquals(27.0, snap.getTotalCarbs(), 0.2); // 18 g/100 g × 1.5
        assertEquals(53.0, snap.getEstimatedGi(), 0.1);
        verify(off, never()).searchProducts(anyString(), anyInt());
    }

    @Test
    void whiteBreadHasHigherGiThanPlainBread() throws Exception {
        FoodCompositionService svc = service();
        assertEquals(75.0, svc.compose(null, List.of(new FoodPortion("white bread", 100))).getEstimatedGi(), 0.1);
        assertEquals(70.0, svc.compose(null, List.of(new FoodPortion("bread", 100))).getEstimatedGi(), 0.1);
    }

    @Test
    void unknownFoodDoesNotInventAMeal() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(new FoodPortion("zzzz-not-a-food", 100)));
        assertEquals(0.0, snap.getTotalCarbs(), 0.01);
        assertNull(snap.getEstimatedGi());
        assertEquals("UNMATCHED", snap.getSource());
    }

    @Test
    void eggHasNoGlycemicIndex() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(new FoodPortion("egg", 60)));
        assertNull(snap.getEstimatedGi());
        assertNull(snap.getGlycemicLoad());
        assertTrue(snap.getProtein() > 0);
    }

    @Test
    void typedWeightScalesRiceAndLoggedCarbsWithoutWeightKeepTheLoggedTotal() throws Exception {
        FoodCompositionService svc = service();
        NutritionSnapshot weighed = svc.composeFromText("rice 150 g", "", null);
        assertEquals(42.0, weighed.getTotalCarbs(), 0.2);
        assertEquals(72.0, weighed.getEstimatedGi(), 0.1);

        NutritionSnapshot logged = svc.composeFromText("rice", "", 60.0);
        assertEquals(60.0, logged.getTotalCarbs(), 0.1);
        assertEquals(72.0, logged.getEstimatedGi(), 0.1);
    }

    @Test
    void carbGramsAloneDoNotInventAnIndex() throws Exception {
        NutritionSnapshot snap = service().composeFromText("20g", "", 20.0);
        assertEquals(20.0, snap.getTotalCarbs(), 0.01);
        assertNull(snap.getEstimatedGi());
        assertEquals("MANUAL_CARBS", snap.getSource());
    }

    @Test
    void repeatedRaffaelloPortionsUseTheLabelAndSumTheWeight() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(
                new FoodPortion("Raffaello", 15, true),
                new FoodPortion("Raffaello", 15, true),
                new FoodPortion("Raffaello", 15, true)));
        assertEquals(17.4, snap.getTotalCarbs(), 0.1);
        assertEquals(21.7, snap.getFat(), 0.1);
        assertEquals(3.3, snap.getProtein(), 0.1);
        assertNull(snap.getEstimatedGi());
        assertEquals(List.of("Raffaello 45 g"), snap.getNormalizedFoods());
        assertEquals("FOOD_CATALOG", snap.getSource());
    }

    @Test
    void catalogHitDoesNotCallOpenFoodFacts() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("apple", 100)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertTrue(snap.getTotalCarbs() > 0);
        verify(off, never()).lookupByBarcode(anyString());
        verify(off, never()).searchProducts(anyString(), anyInt());
    }

    @Test
    void unknownFoodFallsBackToOffSearch() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto product = packagedBar();
        when(off.searchProducts("Protein Bar XYZ", 5)).thenReturn(List.of(product));
        when(off.toNutritionSnapshot(eq(product), eq(50.0))).thenAnswer(inv -> {
            OFFProductDto p = inv.getArgument(0);
            double g = inv.getArgument(1);
            double scale = g / 100.0;
            return NutritionSnapshot.builder()
                    .source("OPEN_FOOD_FACTS")
                    .absorptionMode("GI_GL_ENHANCED")
                    .confidence(0.9)
                    .totalCarbs(p.getNutriments().getCarbohydrates100g() * scale)
                    .fiber(p.getNutriments().getFiber100g() * scale)
                    .protein(p.getNutriments().getProteins100g() * scale)
                    .fat(p.getNutriments().getFat100g() * scale)
                    .estimatedGi(55.0)
                    .glycemicLoad(17.5)
                    .normalizedFoods(List.of(p.getProductName()))
                    .build();
        });

        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("Protein Bar XYZ", 50)));
        assertEquals("OPEN_FOOD_FACTS", snap.getSource());
        assertEquals(20.0, snap.getTotalCarbs(), 0.1);
        assertEquals(10.0, snap.getProtein(), 0.1);
        assertEquals(55.0, snap.getEstimatedGi(), 0.1);
        verify(off).searchProducts("Protein Bar XYZ", 5);
        verify(off, never()).lookupByBarcode(anyString());
    }

    @Test
    void barcodeFallsBackToOffLookup() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto product = packagedBar();
        when(off.lookupByBarcode("3017620425035")).thenReturn(Optional.of(product));
        when(off.toNutritionSnapshot(eq(product), eq(50.0))).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS")
                .absorptionMode("GI_GL_ENHANCED")
                .confidence(0.9)
                .totalCarbs(20.0)
                .fiber(2.5)
                .protein(10.0)
                .fat(5.0)
                .estimatedGi(55.0)
                .glycemicLoad(9.6)
                .normalizedFoods(List.of(product.getProductName()))
                .build());

        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("3017620425035", 50)));
        assertEquals("OPEN_FOOD_FACTS", snap.getSource());
        assertEquals(20.0, snap.getTotalCarbs(), 0.1);
        verify(off).lookupByBarcode("3017620425035");
        verify(off, never()).searchProducts(anyString(), anyInt());
    }

    @Test
    void mixedCatalogAndOffSources() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto product = packagedBar();
        when(off.searchProducts("Protein Bar XYZ", 5)).thenReturn(List.of(product));
        when(off.toNutritionSnapshot(eq(product), eq(50.0))).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS")
                .absorptionMode("GI_GL_ENHANCED")
                .confidence(0.9)
                .totalCarbs(20.0)
                .fiber(2.5)
                .protein(10.0)
                .fat(5.0)
                .estimatedGi(50.0)
                .glycemicLoad(8.8)
                .normalizedFoods(List.of(product.getProductName()))
                .build());

        NutritionSnapshot snap = service(off).compose(null, List.of(
                new FoodPortion("apple", 100),
                new FoodPortion("Protein Bar XYZ", 50)));
        assertEquals("MIXED", snap.getSource());
        // apple ~14g carbs + bar 20g
        assertEquals(34.0, snap.getTotalCarbs(), 0.5);
    }

    @Test
    void unknownFoodStaysUnmatchedWhenOffMisses() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        when(off.searchProducts(anyString(), anyInt())).thenReturn(List.of());
        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("zzzz-not-a-food", 100)));
        assertEquals("UNMATCHED", snap.getSource());
        assertEquals(0.0, snap.getTotalCarbs(), 0.01);
    }

    @Test
    void buckwheatUsesCatalogNotAbsurdOffHit() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto junk = packagedBar();
        junk.setProductName("Buckwheat candy syrup");
        junk.getNutriments().setCarbohydrates100g(385.0); // impossible; caused 770 g for 200 g
        when(off.searchProducts(anyString(), anyInt())).thenReturn(List.of(junk));
        when(off.toNutritionSnapshot(any(), anyDouble())).thenAnswer(inv -> {
            OFFProductDto p = inv.getArgument(0);
            double g = inv.getArgument(1);
            return NutritionSnapshot.builder()
                    .source("OPEN_FOOD_FACTS")
                    .totalCarbs(p.getNutriments().getCarbohydrates100g() * g / 100.0)
                    .fiber(0.0).protein(0.0).fat(0.0)
                    .build();
        });

        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("buckwheat", 200)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertEquals(40.0, snap.getTotalCarbs(), 0.5); // cooked ~20 g/100 g
        verify(off, never()).searchProducts(anyString(), anyInt());
    }

    @Test
    void offFallbackRejectsImpossibleCarbsPer100g() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto junk = packagedBar();
        junk.setProductName("Mystery syrup");
        junk.getNutriments().setCarbohydrates100g(385.0);
        OFFProductDto ok = packagedBar();
        ok.setProductName("Mystery bar");
        ok.getNutriments().setCarbohydrates100g(40.0);
        when(off.searchProducts("Mystery syrup xyz", 5)).thenReturn(List.of(junk, ok));
        when(off.toNutritionSnapshot(eq(ok), eq(50.0))).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS")
                .totalCarbs(20.0)
                .fiber(2.5)
                .protein(10.0)
                .fat(5.0)
                .estimatedGi(55.0)
                .build());

        NutritionSnapshot snap = service(off).compose(null, List.of(new FoodPortion("Mystery syrup xyz", 50)));
        assertEquals("OPEN_FOOD_FACTS", snap.getSource());
        assertEquals(20.0, snap.getTotalCarbs(), 0.1);
        verify(off).toNutritionSnapshot(eq(ok), eq(50.0));
    }

    @Test
    void borrowedGiIsWeightedAndNamedInSnapshot() {
        var rows = List.of(new che.glucosemonitorbe.service.nutrition.catalog.CatalogRow(
                1L, "carrot, boiled", "carrot, boiled", "vegetable", 8, 3, 0.8, 0.2, 35, 1, null, 80,
                39.0, "borrowed", "donor", 2L),
                new che.glucosemonitorbe.service.nutrition.catalog.CatalogRow(
                2L, "carrot, raw", "carrot, raw", "vegetable", 9, 3, 0.9, 0.2, 41, 1, null, 80,
                35.0, "measured", "src", null));
        FoodCatalog catalog = new FoodCatalog(
                che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex.of(rows));
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        FoodCompositionService svc = new FoodCompositionService(catalog, new GlycemicPatternMatchingService(repo));

        NutritionSnapshot snap = svc.compose(null, List.of(new FoodPortion("carrot, boiled", 100)));

        assertEquals(List.of("carrot, boiled \u2190 carrot, raw"), snap.getGiBorrowedFoods());
        assertEquals(39.0, snap.getEstimatedGi(), 0.01);
    }

    @Test
    void measuredGiLeavesBorrowedListEmpty() throws Exception {
        NutritionSnapshot snap = service().compose(null, List.of(new FoodPortion("juice", 200)));
        assertTrue(snap.getGiBorrowedFoods().isEmpty());
    }

    @Test
    void borrowedGiWithoutDonorIsNotUsed() {
        var rows = List.of(new che.glucosemonitorbe.service.nutrition.catalog.CatalogRow(
                1L, "carrot, boiled", "carrot, boiled", "vegetable", 8, 3, 0.8, 0.2, 35, 1, null, 80,
                39.0, "borrowed", "donor", null));
        FoodCatalog catalog = new FoodCatalog(
                che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex.of(rows));
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        FoodCompositionService svc = new FoodCompositionService(catalog, new GlycemicPatternMatchingService(repo));

        NutritionSnapshot snap = svc.compose(null, List.of(new FoodPortion("carrot, boiled", 100)));

        assertNull(snap.getEstimatedGi());
        assertTrue(snap.getGiBorrowedFoods().isEmpty());
        assertEquals(8.0, snap.getTotalCarbs(), 0.01);
    }

    @Test
    void enrichmentThatNeverAnswersFallsThroughToOffWithinTheSharedBudget() {
        UsdaFdcClient usda = mock(UsdaFdcClient.class);
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenAnswer(inv -> {
            Thread.sleep(60_000);
            return Optional.empty();
        });
        CatalogEnrichmentService enrichment = new CatalogEnrichmentService(
                TestCatalogs.fromLegacySeed(), mock(FoodCatalogRepository.class), usda,
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        when(off.searchProducts(any(), anyInt())).thenReturn(List.of());
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        FoodCompositionService service = new FoodCompositionService(TestCatalogs.fromLegacySeed(),
                new GlycemicPatternMatchingService(repo), off, enrichment);

        long start = System.nanoTime();
        NutritionSnapshot snap = service.compose(null, List.of(new FoodPortion("zorblax", 100),
                new FoodPortion("flumpet", 100), new FoodPortion("quaxel", 100)));
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertTrue(ms < 3500, "compose took " + ms + " ms");
        assertEquals("UNMATCHED", snap.getSource());
        verify(off, times(3)).searchProducts(any(), anyInt());
    }

    @Test
    void commentWordsAreNeverSentToUsdaNorRecordedAsMisses() {
        UsdaFdcClient usda = mock(UsdaFdcClient.class);
        when(usda.enabled()).thenReturn(true);
        when(usda.searchGeneric(any(), any())).thenReturn(Optional.empty());
        FoodCatalogRepository catalogRepo = mock(FoodCatalogRepository.class);
        CatalogEnrichmentService enrichment = new CatalogEnrichmentService(
                TestCatalogs.fromLegacySeed(), catalogRepo, usda,
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        FoodCompositionService service = new FoodCompositionService(TestCatalogs.fromLegacySeed(),
                new GlycemicPatternMatchingService(repo), null, enrichment);

        NutritionSnapshot snap = service.composeFromText("rice 150 g", "felt dizzy at the gym", null);

        assertEquals("FOOD_CATALOG", snap.getSource());
        verify(usda, never()).searchGeneric(any(), any());
        verify(catalogRepo, never()).recordMiss(any());
        verify(catalogRepo, never()).recordUntriedMiss(any());

        service.composeFromText("zorblax 100 g", "felt dizzy", null);

        verify(usda).searchGeneric(eq("zorblax"), any());
        verify(catalogRepo).recordMiss("zorblax");
        verify(catalogRepo, never()).recordMiss("felt dizzy");
    }

    // ---- breakdown with catalog ids ----

    @Test
    void breakdownCarriesCatalogIdForExactMatch() throws Exception {
        long buckwheatId = TestCatalogs.fromLegacySeed().findExact("buckwheat").foodId();
        NutritionSnapshot n = service().compose(null, List.of(new FoodPortion("buckwheat", 150, false, null),
                new FoodPortion("milk", 200, false, null)));
        assertEquals(n.getNormalizedFoods(), n.getFoodMassBreakdown().stream()
                .map(NutritionSnapshot.FoodMassBreakdown::getLabel).toList());
        assertEquals(buckwheatId, n.getFoodMassBreakdown().get(0).getFoodId());
        assertEquals(150.0, n.getFoodMassBreakdown().get(0).getMassG(), 0.001);
        assertEquals(n.getTotalCarbs(), n.getFoodMassBreakdown().stream()
                .mapToDouble(NutritionSnapshot.FoodMassBreakdown::getCarbs).sum(), 0.11);
    }

    @Test
    void guessedMatchHasNoFoodId() throws Exception {
        NutritionSnapshot n = service().compose(null, List.of(new FoodPortion("dried apricots", 40, false, null)));
        assertFalse(n.getInexactMatches().isEmpty());
        assertNull(n.getFoodMassBreakdown().get(0).getFoodId());
    }

    @Test
    void usdaMatchKeepsItsFoodId() throws Exception {
        CatalogEnrichmentService enrichment = mock(CatalogEnrichmentService.class);
        when(enrichment.enrich(eq("dried apricots"), any()))
                .thenReturn(Optional.of(usdaFood("apricots, dried, sulfured, uncooked", 62.6)));
        NutritionSnapshot n = serviceWith(enrichment, null)
                .compose(null, List.of(new FoodPortion("dried apricots", 100, false, null)));
        assertEquals(5000L, n.getFoodMassBreakdown().get(0).getFoodId());
    }

    @Test
    void offProductHasNoFoodIdButKeepsItsName() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto product = packagedBar();
        when(off.searchProducts("Protein Bar XYZ", 5)).thenReturn(List.of(product));
        when(off.toNutritionSnapshot(eq(product), eq(50.0))).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS").totalCarbs(20.0).fiber(2.5).protein(10.0).fat(5.0)
                .normalizedFoods(List.of("Protein Bar XYZ")).build());
        NutritionSnapshot n = service(off).compose(null, List.of(new FoodPortion("Protein Bar XYZ", 50, false, null)));
        NutritionSnapshot.FoodMassBreakdown b = n.getFoodMassBreakdown().get(0);
        assertNull(b.getFoodId());
        assertEquals("Protein Bar XYZ", b.getOffProductName());
        assertEquals(20.0, b.getCarbs(), 0.001);
    }

    @Test
    void unmatchedItemWithoutGramsHasNullMass() throws Exception {
        NutritionSnapshot n = service().compose(null, List.of(new FoodPortion("zzzz-not-a-food", 0, false, null)));
        assertNull(n.getFoodMassBreakdown().get(0).getMassG());
        NutritionSnapshot g = service().compose(null, List.of(new FoodPortion("zzzz-not-a-food", 80, false, null)));
        assertEquals(80.0, g.getFoodMassBreakdown().get(0).getMassG(), 0.001);
    }

    @Test
    void offItemWithoutGramsHasNullMass() throws Exception {
        OpenFoodFactsService off = mock(OpenFoodFactsService.class);
        OFFProductDto product = packagedBar();
        when(off.searchProducts("Protein Bar XYZ", 5)).thenReturn(List.of(product));
        when(off.toNutritionSnapshot(eq(product), eq(50.0))).thenReturn(NutritionSnapshot.builder()
                .source("OPEN_FOOD_FACTS").totalCarbs(20.0).fiber(2.5).protein(10.0).fat(5.0)
                .normalizedFoods(List.of("Protein Bar XYZ")).build());
        NutritionSnapshot n = service(off).compose(null, List.of(new FoodPortion("Protein Bar XYZ", 0, false, null)));
        assertNull(n.getFoodMassBreakdown().get(0).getMassG());
        assertEquals(20.0, n.getFoodMassBreakdown().get(0).getCarbs(), 0.001);
    }

    // ---- lookup order: exact catalog → USDA → last-word guess (marked) → OFF ----

    private FoodCompositionService serviceWith(CatalogEnrichmentService enrichment, OpenFoodFactsService off)
            throws Exception {
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        return new FoodCompositionService(TestCatalogs.fromLegacySeed(),
                new GlycemicPatternMatchingService(repo), off, enrichment);
    }

    private static FoodCatalog.Match usdaFood(String name, double carbs100g) {
        return new FoodCatalog.Match(5000, name, null, carbs100g, 7.0, 3.0, 0.5, 240, null, null, null, null,
                null, 100);
    }

    @Test
    void usdaIsAskedBeforeGuessingFromTheLastWord() throws Exception {
        CatalogEnrichmentService enrichment = mock(CatalogEnrichmentService.class);
        when(enrichment.enrich(eq("dried apricots"), any()))
                .thenReturn(Optional.of(usdaFood("apricots, dried, sulfured, uncooked", 62.6)));
        NutritionSnapshot snap = serviceWith(enrichment, null)
                .compose(null, List.of(new FoodPortion("dried apricots", 100)));
        assertEquals(62.6, snap.getTotalCarbs(), 0.1);
        assertTrue(snap.getInexactMatches().isEmpty());
    }

    @Test
    void exactCatalogMatchNeverAsksUsda() throws Exception {
        CatalogEnrichmentService enrichment = mock(CatalogEnrichmentService.class);
        NutritionSnapshot snap = serviceWith(enrichment, null).compose(null, List.of(new FoodPortion("grapes", 100)));
        assertEquals(18.0, snap.getTotalCarbs(), 0.1);
        verify(enrichment, never()).enrich(any(), any());
        assertTrue(snap.getInexactMatches().isEmpty());
    }

    @Test
    void lastWordGuessIsMarkedAsInexact() throws Exception {
        CatalogEnrichmentService enrichment = mock(CatalogEnrichmentService.class);
        when(enrichment.enrich(any(), any())).thenReturn(Optional.empty());
        NutritionSnapshot snap = serviceWith(enrichment, null)
                .compose(null, List.of(new FoodPortion("macaroni and cheese", 200)));
        assertEquals("FOOD_CATALOG", snap.getSource());
        assertEquals(List.of("macaroni and cheese → cheese"), snap.getInexactMatches());
        assertEquals(Boolean.TRUE, snap.getMassEstimated());
    }

    // -- LLM GI fallback (2026-11-29 spaghetti card: parsley's GI 5 became the meal's GI) --

    private static CatalogRow food(long id, String name, double carbs, double protein, double fat,
                                   Double gi, String kind) {
        return new CatalogRow(id, name, name, null, carbs, 0, protein, fat, 100, 10, null, 100,
                gi, kind, gi == null ? null : "internal-yolo", null);
    }

    /** The dev-DB rows the spaghetti photo matched: only parsley had a GI. */
    private static List<CatalogRow> pastaRows() {
        return List.of(
                food(1008, "spaghetti cooked", 30.9, 8.86, 0.21, null, null),
                food(1088, "bacon", 4.24, 29.5, 25.9, null, null),
                food(1151, "parmesan cheese", 13.9, 28.4, 27.8, null, null),
                food(101, "parsley", 6.0, 3.0, 0.8, 5.0, "legacy"));
    }

    private static FoodCompositionService serviceOn(FoodCatalog catalog) {
        GlycemicResponsePatternRepository repo = mock(GlycemicResponsePatternRepository.class);
        when(repo.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        return new FoodCompositionService(catalog, new GlycemicPatternMatchingService(repo));
    }

    private static List<FoodPortion> pastaPhoto(Double spaghettiGi) {
        return List.of(new FoodPortion("spaghetti cooked", 100, true, spaghettiGi),
                new FoodPortion("bacon", 100, true, null),
                new FoodPortion("parmesan cheese", 20, true, null),
                new FoodPortion("parsley", 10, true, null));
    }

    @Test
    void lowCarbItemAloneNoLongerSetsTheMealGi() {
        FoodCatalog catalog = new FoodCatalog(FoodCatalogIndex.of(pastaRows()));
        NutritionSnapshot snap = serviceOn(catalog).compose(null, pastaPhoto(null));
        assertEquals(38.5, snap.getTotalCarbs(), 0.1);
        assertNull(snap.getEstimatedGi(), "0.6 g of parsley carbs must not set a 38.5 g meal's GI");
        assertEquals("DEFAULT_DECAY", snap.getAbsorptionMode());
    }

    @Test
    void photoGiEstimateFillsAMissingCatalogGiAndIsCachedOnce() {
        FoodCatalogRepository repository = mock(FoodCatalogRepository.class);
        when(repository.loadAll()).thenReturn(pastaRows());
        FoodCatalog catalog = new FoodCatalog(repository);

        NutritionSnapshot snap = serviceOn(catalog).compose(null, pastaPhoto(50.0));

        // carb-weighted: (50 × 30.9 + 5 × 0.6) / 31.5 ≈ 49.1; bacon and cheese carry no GI
        assertEquals(49.1, snap.getEstimatedGi(), 0.1);
        verify(repository).insertGi(1008L, 50.0, "llm", "photo-estimate", "estimated", null);
        verify(repository, times(1)).insertGi(anyLong(), anyDouble(), any(), any(), any(), any());
        verify(repository, times(2)).loadAll(); // startup + one reload after caching
    }

    @Test
    void catalogGiWinsOverThePhotoEstimate() {
        FoodCatalogRepository repository = mock(FoodCatalogRepository.class);
        when(repository.loadAll()).thenReturn(List.of(food(1, "rice", 28, 2.7, 0.3, 73.0, "measured")));
        FoodCatalog catalog = new FoodCatalog(repository);

        NutritionSnapshot snap = serviceOn(catalog).compose(null,
                List.of(new FoodPortion("rice", 150, true, 40.0)));

        assertEquals(73.0, snap.getEstimatedGi(), 0.01);
        verify(repository, never()).insertGi(anyLong(), anyDouble(), any(), any(), any(), any());
    }

    @Test
    void photoGiEstimateIsClampedToAPlausibleRange() {
        assertEquals(20.0, FoodCompositionService.plausibleEstimate(3.0), 0.001);
        assertEquals(100.0, FoodCompositionService.plausibleEstimate(140.0), 0.001);
        assertEquals(55.0, FoodCompositionService.plausibleEstimate(55.0), 0.001);
        assertNull(FoodCompositionService.plausibleEstimate(0.0));
        assertNull(FoodCompositionService.plausibleEstimate(Double.NaN));
        assertNull(FoodCompositionService.plausibleEstimate(null));
    }
}
