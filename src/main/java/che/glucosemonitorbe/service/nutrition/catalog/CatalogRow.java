package che.glucosemonitorbe.service.nutrition.catalog;

/**
 * One flat catalog row: (alias x nutrient row x GI row) for a food. The index picks the winning
 * nutrient row and GI value per food.
 */
public record CatalogRow(long foodId, String alias, String displayName, String category,
                         double carbs100g, double fiber100g, double protein100g, double fat100g,
                         double kcal100g, int nutrientPriority, Double densityGcm3,
                         double typicalServingG, Double gi, String giKind, String giSource,
                         Long giBorrowedFromFoodId) {}
