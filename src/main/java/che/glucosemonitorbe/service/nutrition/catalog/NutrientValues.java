package che.glucosemonitorbe.service.nutrition.catalog;

/** Per-100 g macros of one nutrient source row. */
public record NutrientValues(double carbs100g, double fiber100g, double protein100g,
                             double fat100g, double kcal100g) {}
