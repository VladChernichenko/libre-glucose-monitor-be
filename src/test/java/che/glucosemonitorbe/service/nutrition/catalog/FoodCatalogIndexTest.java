package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FoodCatalogIndexTest {

    private static CatalogRow row(long id, String alias, String name, double carbs, int prio,
                                  Double gi, String kind, Long borrowedFrom) {
        return new CatalogRow(id, alias, name, null, carbs, 1, 1, 1, 50, prio, null, 100,
                gi, kind, gi == null ? null : "src", borrowedFrom);
    }

    private static CatalogRow plain(long id, String alias, double carbs) {
        return row(id, alias, alias, carbs, 50, null, null, null);
    }

    private static FoodCatalogIndex basic() {
        return FoodCatalogIndex.of(List.of(
                plain(1, "grape", 18), plain(2, "apple", 14), plain(3, "tomato", 4),
                plain(4, "potato", 17), plain(5, "strawberry", 8), plain(6, "blueberry", 14),
                plain(7, "cherry", 16), plain(8, "banana", 23), plain(9, "egg", 1),
                plain(10, "french fries", 30), plain(11, "rice", 28)));
    }

    @Test
    void englishPluralsCoverCommonFoodMorphology() {
        assertEquals(List.of("grapes"), FoodCatalogIndex.englishPlurals("grape"));
        assertEquals(List.of("tomatoes"), FoodCatalogIndex.englishPlurals("tomato"));
        assertEquals(List.of("strawberries"), FoodCatalogIndex.englishPlurals("strawberry"));
        assertEquals(List.of("peaches"), FoodCatalogIndex.englishPlurals("peach"));
        assertEquals(List.of("bay leaves"), FoodCatalogIndex.englishPlurals("bay leaf"));
        assertEquals(List.of(), FoodCatalogIndex.englishPlurals("grapes"));
        assertEquals(List.of(), FoodCatalogIndex.englishPlurals("french fries"));
    }

    @Test
    void findResolvesPluralsAndQualifiedPlurals() {
        FoodCatalogIndex i = basic();
        assertEquals(18.0, i.find("grapes").carbs100g(), 0.01);
        assertEquals(18.0, i.find("green grapes").carbs100g(), 0.01);
        assertEquals(14.0, i.find("apples").carbs100g(), 0.01);
        assertEquals(4.0, i.find("tomatoes").carbs100g(), 0.01);
        assertEquals(17.0, i.find("potatoes").carbs100g(), 0.01);
        assertEquals(8.0, i.find("strawberries").carbs100g(), 0.01);
        assertEquals(14.0, i.find("blueberries").carbs100g(), 0.01);
        assertEquals(16.0, i.find("cherries").carbs100g(), 0.01);
        assertEquals(23.0, i.find("bananas").carbs100g(), 0.01);
        assertEquals(1.0, i.find("eggs").carbs100g(), 0.01);
    }

    @Test
    void findStillHitsExactAliases() {
        FoodCatalogIndex i = basic();
        assertEquals(18.0, i.find("grape").carbs100g(), 0.01);
        assertNotNull(i.find("french fries"));
        assertNull(i.find("zzzz-not-a-food"));
    }

    @Test
    void measuredMedianBeatsLegacy() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "bread", "bread", 45, 50, 70.0, "legacy", null),
                row(1, "bread", "bread", 45, 50, 60.0, "measured", null),
                row(1, "bread", "bread", 45, 50, 64.0, "measured", null),
                row(1, "bread", "bread", 45, 50, 80.0, "measured", null)));
        Match m = i.find("bread");
        assertEquals(64.0, m.gi(), 0.001);
        assertEquals("measured", m.giKind());
    }

    @Test
    void borrowedBeatsLlmEstimated() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "pasta", "pasta", 30, 50, 70.0, "estimated", null),
                row(1, "pasta", "pasta", 30, 50, 49.0, "borrowed", 2L)));
        assertEquals(49.0, i.find("pasta").gi(), 0.001);
        assertEquals("borrowed", i.find("pasta").giKind());
    }

    @Test
    void llmEstimatedIsUsedWhenItIsTheOnlyGi() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "pasta", "pasta", 30, 50, 52.0, "estimated", null)));
        assertEquals(52.0, i.find("pasta").gi(), 0.001);
        assertEquals("estimated", i.find("pasta").giKind());
    }

    @Test
    void legacyBeatsBorrowed() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "oats", "oats", 60, 50, 40.0, "borrowed", 2L),
                row(1, "oats", "oats", 60, 50, 55.0, "legacy", null),
                row(2, "other", "other", 10, 50, null, null, null)));
        Match m = i.find("oats");
        assertEquals(55.0, m.gi(), 0.001);
        assertEquals("legacy", m.giKind());
        assertNull(m.giBorrowedFrom());
    }

    @Test
    void borrowedCarriesSourceName() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "carrot", "carrot, raw", 10, 50, null, null, null),
                row(2, "carrot juice", "carrot juice", 9, 50, 39.0, "borrowed", 1L)));
        Match m = i.find("carrot juice");
        assertEquals("borrowed", m.giKind());
        assertEquals(39.0, m.gi(), 0.001);
        assertEquals("carrot, raw", m.giBorrowedFrom());
    }

    @Test
    void lowestPriorityNutrientWins() {
        List<CatalogRow> rows = new ArrayList<>();
        rows.add(row(1, "rice", "rice", 30, 50, null, null, null));
        rows.add(row(1, "rice", "rice", 28, 10, null, null, null));
        assertEquals(28.0, FoodCatalogIndex.of(rows).find("rice").carbs100g(), 0.001);
    }

    @Test
    void findExactDoesNotSplitSegments() {
        FoodCatalogIndex i = basic();
        assertNull(i.findExact("rice with milk"));
        assertNotNull(i.find("rice with milk"));
        assertNotNull(i.findExact("grapes"));
    }

    @Test
    void byFoodIdAndAll() {
        FoodCatalogIndex i = basic();
        assertEquals("grape", i.byFoodId(1).orElseThrow().name());
        assertTrue(i.byFoodId(999).isEmpty());
        assertEquals(11, i.all().size());
    }

    @Test
    void collidingAliasPicksOneFoodWithoutMixing() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(2, "cake", "cake b", 50, 50, 70.0, "measured", null),
                row(1, "cake", "cake a", 40, 50, 30.0, "measured", null),
                row(1, "cake", "cake a", 41, 50, 32.0, "measured", null)));
        Match m = i.find("cake");
        assertEquals(1L, m.foodId());
        assertEquals(40.0, m.carbs100g(), 0.001);
        assertEquals(31.0, m.gi(), 0.001);
    }

    @Test
    void aliasesOfOneFoodAgreeWithByFoodId() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "pasta", "pasta", 30, 50, null, null, null),
                new CatalogRow(1, "spaghetti", "pasta", null, 25, 1, 1, 1, 50, 10, null, 200,
                        50.0, "measured", "src", null)));
        Match viaAlias = i.find("pasta");
        Match viaId = i.byFoodId(1).orElseThrow();
        assertEquals(25.0, viaAlias.carbs100g(), 0.001);
        assertEquals(50.0, viaAlias.gi(), 0.001);
        assertEquals(viaId.carbs100g(), viaAlias.carbs100g(), 0.001);
        assertEquals(viaId.gi(), viaAlias.gi(), 0.001);
        assertEquals(100.0, viaAlias.typicalServingG(), 0.001);
        assertEquals(200.0, i.find("spaghetti").typicalServingG(), 0.001);
    }

    @Test
    void evenCountMeasuredMedianAverages() {
        FoodCatalogIndex i = FoodCatalogIndex.of(List.of(
                row(1, "x", "x", 10, 50, 40.0, "measured", null),
                row(1, "x", "x", 10, 50, 60.0, "measured", null)));
        assertEquals(50.0, i.find("x").gi(), 0.001);
    }
}
