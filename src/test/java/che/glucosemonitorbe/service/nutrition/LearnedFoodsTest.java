package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.repository.GlycemicResponsePatternRepository;
import che.glucosemonitorbe.service.nutrition.catalog.TestCatalogs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Label, typed and model-estimated foods, through the compose path. */
class LearnedFoodsTest {

    private final UUID user = UUID.randomUUID();
    private final Map<String, UserFoodRepository.UserFood> stored = new HashMap<>();
    private UserFoodRepository repo;
    private FoodEstimator estimator;
    private FoodCompositionService service;

    @BeforeEach
    void setUp() throws Exception {
        repo = mock(UserFoodRepository.class);
        when(repo.find(any(), anyString()))
                .thenAnswer(i -> Optional.ofNullable(stored.get(i.<String>getArgument(1))));
        org.mockito.Mockito.doAnswer(i -> {
            UserFoodRepository.UserFood f = i.getArgument(1);
            stored.put(f.name(), f);
            return null;
        }).when(repo).save(any(), any());
        estimator = mock(FoodEstimator.class);
        when(estimator.estimate(anyString())).thenReturn(Optional.empty());
        GlycemicResponsePatternRepository patterns = mock(GlycemicResponsePatternRepository.class);
        when(patterns.findAllByOrderByMealSequencingPriorityAsc()).thenReturn(List.of());
        service = new FoodCompositionService(TestCatalogs.fromLegacySeed(),
                new GlycemicPatternMatchingService(patterns), null, null,
                new LearnedFoods(repo, estimator, null));
    }

    private static FoodPortion typed(String name, double grams, StatedNutrition stated) {
        return new FoodPortion(name, grams, grams <= 0, null, stated);
    }

    @Test
    void numbersForTheWholePortionAreTheTotalsAndAreRemembered() {
        NutritionSnapshot first = service.compose(user, List.of(
                typed("zorblax bar", 0, new StatedNutrition(2.5, 16.5, 7.5, 12.3, null))));
        assertEquals(2.5, first.getTotalCarbs(), 0.05);
        assertEquals(16.5, first.getProtein(), 0.05);
        assertEquals(12.3, first.getFiber(), 0.05);

        NutritionSnapshot again = service.compose(user, List.of(new FoodPortion("Zorblax Bar", 0, true)));
        assertEquals(2.5, again.getTotalCarbs(), 0.05);
        assertEquals("USER_FOOD", again.getSource());
    }

    @Test
    void labelColumnForFiftyGramsScalesToTheStatedWeight() {
        NutritionSnapshot n = service.compose(user, List.of(
                typed("zorblax bar", 100, new StatedNutrition(2.5, 16.5, 7.5, 12.3, 50.0))));
        assertEquals(5.0, n.getTotalCarbs(), 0.05);
        assertEquals(33.0, n.getProtein(), 0.05);
    }

    @Test
    void anAssumedDefaultPortionGivesWayToTheProductsOwnWeight() {
        stored.put("zorblax bar", new UserFoodRepository.UserFood("zorblax bar", 5, 24.6, 33, 15, 50));
        NutritionSnapshot n = service.compose(user, List.of(new FoodPortion("zorblax bar", 150, true)));
        assertEquals(2.5, n.getTotalCarbs(), 0.05);
    }

    @Test
    void unknownFoodIsEstimatedByTheModel() {
        when(estimator.estimate("zorblax")).thenReturn(Optional.of(
                new FoodEstimator.Estimate(40, 5, 20, 10, 60, 50.0)));
        NutritionSnapshot n = service.compose(user, List.of(new FoodPortion("zorblax", 100)));
        assertEquals(40.0, n.getTotalCarbs(), 0.05);
        assertEquals("LLM_ESTIMATE", n.getSource());
    }

    @Test
    void aSingleTypedCarbNumberWithNoWeightAppliesToThisMealOnly() {
        NutritionSnapshot n = service.compose(user, List.of(
                typed("zorblax", 0, new StatedNutrition(40.0, null, null, null, null))));
        assertEquals(40.0, n.getTotalCarbs(), 0.05);
        verify(repo, never()).save(any(), any());
    }
    @Test
    void anUnreadableLabelGivesNoNumbersAndSavesNothing() {
        NutritionSnapshot n = service.compose(user, List.of(
                new FoodPortion("zorblax shake", 40, true, null, StatedNutrition.UNREADABLE)));
        assertEquals(NutritionSnapshot.UNREADABLE_LABEL, n.getSource());
        verify(repo, never()).save(any(), any());
        verify(estimator, never()).estimate(anyString());
    }

    @Test
    void anUnreadableLabelOfASavedProductUsesWhatIsSaved() {
        stored.put("zorblax shake", new UserFoodRepository.UserFood("zorblax shake", 52, 14, 20, 2, 25));
        NutritionSnapshot n = service.compose(user, List.of(
                new FoodPortion("zorblax shake", 25, true, null, StatedNutrition.UNREADABLE)));
        assertEquals(13.0, n.getTotalCarbs(), 0.05);
        assertEquals("Saved product, per 25 g: carbs 13 g, protein 5 g, fat 0.5 g, fibre 3.5 g", n.getLabelNote());
    }

}
