package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.assistant.chat.IntentClassifier.FoodItem;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.FoodPortion;
import che.glucosemonitorbe.service.nutrition.MealPhotoRecognizer;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** "Pizza 2 slices" typed without a photo keeps its two slices. */
class MealNutritionResolverPiecesTest {

    private final MealPhotoRecognizer recognizer = mock(MealPhotoRecognizer.class);
    private final FoodCompositionService composition = mock(FoodCompositionService.class);
    private final MealNutritionResolver resolver =
            new MealNutritionResolver(mock(NotePhotoStorageService.class), recognizer, composition);

    @Test
    @SuppressWarnings("unchecked")
    void pizzaSlicesAreWeighedByTheStatedDiameter() {
        resolver.resolve(null, List.of(new FoodItem("Pizza", null, 2.0, 180.0, 30.0),
                new FoodItem("pizza margherita", null, 2.0, 1500.0, 45.0), new FoodItem("cake", null, 2.0, 160.0, 30.0),
                new FoodItem("pizza", null, 2.0, null)));

        ArgumentCaptor<List<FoodPortion>> portions = ArgumentCaptor.forClass(List.class);
        verify(composition).compose(any(), portions.capture());
        List<Double> grams = portions.getValue().stream().map(FoodPortion::grams).toList();
        assertEquals(164.9, grams.get(0), 0.1);
        assertEquals(278.3, grams.get(1), 0.1);
        assertEquals(160.0, grams.get(2), 0.1, "the formula is for pizza only");
        assertEquals(164.9, grams.get(3), 0.1, "no size and no estimate: a 30 cm pizza");
    }

    @Test
    @SuppressWarnings("unchecked")
    void gramsComeFromTheWeightThenTheUniformPieceThenTheEstimate() {
        when(recognizer.uniformPieceGrams("khinkali", 5.0)).thenReturn(OptionalDouble.of(450));
        when(recognizer.uniformPieceGrams("cake", 2.0)).thenReturn(OptionalDouble.empty());

        resolver.resolve(null, List.of(new FoodItem("cake", null, 2.0, 220.0), new FoodItem("khinkali", null, 5.0, 300.0),
                new FoodItem("bread", 40.0, 2.0, 70.0), new FoodItem("soup", null)));

        ArgumentCaptor<List<FoodPortion>> portions = ArgumentCaptor.forClass(List.class);
        verify(composition).compose(any(), portions.capture());
        assertEquals(List.of(220.0, 450.0, 40.0, MealNutritionResolver.DEFAULT_PORTION_G),
                portions.getValue().stream().map(FoodPortion::grams).toList());
    }
}
