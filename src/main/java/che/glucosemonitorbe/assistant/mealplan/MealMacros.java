package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;

import java.util.List;

/**
 * The meal a pause is chosen for, in grams; {@code gi} is optional (null = the model's default GI).
 * {@code foods} is the per-food breakdown the totals came from; null when there is none (older cards,
 * hand-entered meals).
 */
public record MealMacros(double carbs, double fat, double protein, double fiber, Double gi,
                         List<NutritionSnapshot.FoodMassBreakdown> foods) {

    /** A meal without a per-food breakdown. */
    public MealMacros(double carbs, double fat, double protein, double fiber, Double gi) {
        this(carbs, fat, protein, fiber, gi, null);
    }

    /** The same totals without the breakdown. */
    public MealMacros withoutFoods() {
        return new MealMacros(carbs, fat, protein, fiber, gi, null);
    }
}
