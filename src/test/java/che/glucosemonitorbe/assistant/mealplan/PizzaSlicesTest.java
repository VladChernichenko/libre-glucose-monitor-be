package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.FoodPortion;
import che.glucosemonitorbe.service.nutrition.MealPhotoRecognizer;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PizzaSlicesTest {

    private final MealPhotoRecognizer recognizer = mock(MealPhotoRecognizer.class);
    private final FoodCompositionService composition = mock(FoodCompositionService.class);
    private final MealNutritionResolver resolver =
            new MealNutritionResolver(mock(NotePhotoStorageService.class), recognizer, composition);

    @Test
    void a45cmPizzaIsCutIntoEightAndA30cmOneIntoSix() {
        assertEquals(278.3, PizzaSlices.grams(2, 45), 0.1);
        assertEquals(164.9, PizzaSlices.grams(2, 30), 0.1);
    }

    /** The weight the resolver ends up with for a photo of a pizza the model puts at 330 g. */
    @SuppressWarnings("unchecked")
    private double photoGrams(String description, boolean estimated) {
        when(recognizer.recognize(any(), any(), any(), any(), any()))
                .thenReturn(List.of(new FoodPortion("pizza", 330, estimated, 60.0)));
        resolver.resolve(null, new byte[]{1}, "image/jpeg", description, List.of());
        ArgumentCaptor<List<FoodPortion>> portions = ArgumentCaptor.forClass(List.class);
        verify(composition, org.mockito.Mockito.atLeastOnce()).compose(any(), portions.capture());
        return portions.getValue().get(0).grams();
    }

    @Test
    void theStatedDiameterAndSlicesBeatThePhotoEstimate() {
        assertEquals(278.3, photoGrams("Pizza 2 slices 45cm", true), 0.1);
        assertEquals(164.9, photoGrams("2 куска, 30 см", true), 0.1);
    }

    @Test
    void thePhotoEstimateStaysWhenTheTextDoesNotSettleTheWeight() {
        assertEquals(330, photoGrams("2 slices", true), 0.1);
        assertEquals(330, photoGrams("45cm", true), 0.1);
        assertEquals(330, photoGrams("2 slices 45cm 250 g", true), 0.1);
        assertEquals(330, photoGrams(null, true), 0.1);
        assertEquals(330, photoGrams("2 slices 45cm", false), 0.1, "a weight on a scale is measured");
    }
}
