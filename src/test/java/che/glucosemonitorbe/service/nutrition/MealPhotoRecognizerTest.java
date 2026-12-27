package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.service.nutrition.catalog.CatalogRow;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MealPhotoRecognizerTest {

    private static CatalogRow row(long id, String alias, String name, double servingG) {
        return new CatalogRow(id, alias, name, "georgian dish", 21.5, 0, 10, 12, 232, 30, null, servingG,
                null, null, null, null);
    }

    private final FoodCatalog catalog = new FoodCatalog(FoodCatalogIndex.of(List.of(
            row(1, "khinkali, meat", "khinkali, meat", 90),
            row(1, "khinkali", "khinkali, meat", 90),
            row(2, "khachapuri imeruli", "khachapuri imeruli", 200),
            row(3, "rice, white, medium-grain, cooked, unenriched", "rice, white, medium-grain, cooked, unenriched",
                    100))));

    private final MealPhotoRecognizer recognizer =
            new MealPhotoRecognizer(null, new ObjectMapper(), catalog);

    @Test
    void parseKeepsNamesAndGramsAndDropsNothingElse() {
        List<FoodPortion> foods = recognizer.parse("""
                {"foods":[{"name":"juice","grams":180},{"name":"","grams":10},{"name":"bread","grams":0}]}
                """);
        assertEquals(1, foods.size());
        assertEquals("juice", foods.get(0).name());
        assertEquals(180, foods.get(0).grams(), 0.01);
        assertTrue(foods.get(0).massEstimated());
    }

    @Test
    void parseStripsAMarkdownFence() {
        List<FoodPortion> foods = recognizer.parse("""
                ```json
                {"foods":[{"name":"banana","grams":120}]}
                ```
                """);
        assertEquals("banana", foods.get(0).name());
        assertEquals(120, foods.get(0).grams(), 0.01);
    }

    @Test
    void promptAsksForWholeDishesFromTheCatalogVocabulary() {
        String prompt = recognizer.prompt();
        assertTrue(prompt.contains("khinkali, meat"), prompt);
        assertTrue(prompt.contains("khachapuri imeruli"), prompt);
        // long USDA descriptions are not useful names for the model
        assertFalse(prompt.contains("medium-grain"), prompt);
        assertFalse(prompt.contains("not one combined dish name"), prompt);
        assertTrue(prompt.contains("\"count\""), prompt);
    }

    @Test
    void countedPiecesUseTheCatalogPieceWeight() {
        List<FoodPortion> foods = recognizer.parse("""
                {"foods":[{"name":"khinkali","grams":50,"count":5}]}
                """);
        assertEquals(450, foods.get(0).grams(), 0.01);
        assertTrue(foods.get(0).massEstimated());
    }

    @Test
    void parseKeepsThePerItemGiEstimateAndDropsZero() {
        List<FoodPortion> foods = recognizer.parse("""
                {"foods":[{"name":"spaghetti","grams":100,"gi":50},{"name":"bacon","grams":100,"gi":0},
                          {"name":"parsley","grams":10}]}
                """);
        assertEquals(50.0, foods.get(0).giEstimate(), 0.01);
        assertNull(foods.get(1).giEstimate());
        assertNull(foods.get(2).giEstimate());
    }

    @Test
    void promptAsksForAPerItemGi() {
        String prompt = recognizer.prompt();
        assertTrue(prompt.contains("\"gi\":number"), prompt);
        assertTrue(prompt.contains("glycemic index as eaten"), prompt);
    }

    @Test
    void countForAnUnknownFoodKeepsTheModelGrams() {
        List<FoodPortion> foods = recognizer.parse("""
                {"foods":[{"name":"mystery pie","grams":150,"count":2}]}
                """);
        assertEquals(150, foods.get(0).grams(), 0.01);
    }

    @org.junit.jupiter.api.Test
    void theTextSentWithThePhotoGoesIntoThePrompt() {
        MealPhotoRecognizer r = new MealPhotoRecognizer(null, new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(FoodCatalog.class));
        org.assertj.core.api.Assertions.assertThat(r.prompt(" Lobiani,\n \"half\" "))
                .contains("described it as: \"Lobiani, 'half'\"");
        org.assertj.core.api.Assertions.assertThat(r.prompt("  ")).isEqualTo(r.prompt());
    }
}
