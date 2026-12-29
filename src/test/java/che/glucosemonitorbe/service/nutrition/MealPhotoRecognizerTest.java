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
    void piecesThatDifferInSizeKeepTheModelWeight() {
        FoodCatalog catalog = org.mockito.Mockito.mock(FoodCatalog.class);
        MealPhotoRecognizer r = new MealPhotoRecognizer(null, new com.fasterxml.jackson.databind.ObjectMapper(), catalog);
        var foods = r.parse("""
                {"foods":[{"name":"chicken breast","grams":220,"count":1},
                          {"name":"khachapuri adjaruli","grams":550,"count":1},
                          {"name":"egg noodles","grams":180,"count":1}]}
                """);
        assertEquals(220, foods.get(0).grams(), 0.01);
        assertEquals(550, foods.get(1).grams(), 0.01);
        assertEquals(180, foods.get(2).grams(), 0.01);
        org.mockito.Mockito.verifyNoInteractions(catalog);
    }

    @Test
    void uniformPiecesAreRecognisedByTheirHeadWord() {
        for (String name : List.of("khinkali", "khinkali, meat", "pelmeni", "Dumplings", "boiled egg", "eggs", "manti")) {
            assertTrue(MealPhotoRecognizer.uniformPieces(name), name);
        }
        for (String name : List.of("eggplant", "egg noodles", "bread", "pizza", "chicken breast", "apple")) {
            org.junit.jupiter.api.Assertions.assertFalse(MealPhotoRecognizer.uniformPieces(name), name);
        }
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

    @org.junit.jupiter.api.Test
    void aWeightTypedByThePersonIsMeasuredAndBeatsTheScale() {
        MealPhotoRecognizer r = new MealPhotoRecognizer(null, new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(FoodCatalog.class));
        org.assertj.core.api.Assertions.assertThat(r.prompt("rice 120 g"))
                .contains("for exactly that many pieces").contains("such as a pizza diameter").contains("list the foods from this description").contains("wins over a scale reading").contains("set count to 0 and weighed to true:");
    }

    @org.junit.jupiter.api.Test
    void promptAsksToReadAKitchenScale() {
        MealPhotoRecognizer r = new MealPhotoRecognizer(null, new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(FoodCatalog.class));
        org.assertj.core.api.Assertions.assertThat(r.prompt())
                .contains("kitchen scale").contains("\"weighed\":boolean")
                .contains("still set count if items are countable whole pieces")
                .contains("return {\"foods\":[]}").contains("visual scale cues");
    }

    @org.junit.jupiter.api.Test
    void aWeightReadFromAScaleIsMeasuredAndNotReplacedByPieceWeights() {
        FoodCatalog catalog = org.mockito.Mockito.mock(FoodCatalog.class);
        MealPhotoRecognizer r = new MealPhotoRecognizer(null, new com.fasterxml.jackson.databind.ObjectMapper(), catalog);
        var foods = r.parse("""
                {"foods":[{"name":"khinkali","grams":212,"count":3,"weighed":true},
                          {"name":"salad","grams":80,"count":0,"weighed":false}]}
                """);
        assertEquals(212, foods.get(0).grams(), 0.01);
        org.junit.jupiter.api.Assertions.assertFalse(foods.get(0).massEstimated());
        org.junit.jupiter.api.Assertions.assertTrue(foods.get(1).massEstimated());
        org.mockito.Mockito.verifyNoInteractions(catalog);
    }

    @org.junit.jupiter.api.Test
    void twoPhotosGoToTheModelTogetherWithTheSameMealInstruction() throws Exception {
        var gateway = org.mockito.Mockito.mock(che.glucosemonitorbe.ai.QwenGatewayService.class);
        org.mockito.Mockito.when(gateway.isAvailable()).thenReturn(true);
        MealPhotoRecognizer r = new MealPhotoRecognizer(gateway, new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(FoodCatalog.class));

        r.recognize(new byte[]{1}, "image/jpeg", null, new byte[]{2}, "image/png");
        r.recognize(new byte[]{1}, "image/jpeg", null, null, null);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.List<String>> urls = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(gateway).analyzeImagesSync(urls.capture(), prompt.capture());
        org.assertj.core.api.Assertions.assertThat(urls.getValue())
                .containsExactly("data:image/jpeg;base64,AQ==", "data:image/png;base64,Ag==");
        org.assertj.core.api.Assertions.assertThat(prompt.getValue())
                .contains("multiple photos of the SAME single meal").contains("do NOT double-count");
        var single = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(gateway).analyzeImageSync(org.mockito.ArgumentMatchers.eq("AQ=="),
                org.mockito.ArgumentMatchers.eq("image/jpeg"), single.capture());
        org.assertj.core.api.Assertions.assertThat(single.getValue()).doesNotContain("multiple photos");
    }

    @Test
    void readsANutritionLabelAndTakesTheNetWeightWhenNoPortionIsGiven() {
        List<FoodPortion> foods = recognizer.parse("""
                {"foods":[{"name":"protein bar","grams":0,"label":
                {"netGrams":50,"columns":[{"basisGrams":50,"kcal":187,"carbs":2.5,"protein":16.5,"fat":7.5,"fiber":12.3}]}}]}""");
        org.junit.jupiter.api.Assertions.assertEquals(50.0, foods.get(0).grams());
        org.junit.jupiter.api.Assertions.assertEquals(2.5, foods.get(0).stated().carbs());
        org.junit.jupiter.api.Assertions.assertEquals(50.0, foods.get(0).stated().basisGrams());
    }
    /** A label may give its numbers per serving; reading them as per 100 g shrinks them to a quarter. */
    @Test
    void thePromptAsksForTheLabelsOwnBasis() {
        assertTrue(MealPhotoRecognizer.PROMPT_TEMPLATE.contains("leave it out if no weight is printed"));
        assertTrue(MealPhotoRecognizer.PROMPT_TEMPLATE.contains("Only transcribe the table"));
    }

}
