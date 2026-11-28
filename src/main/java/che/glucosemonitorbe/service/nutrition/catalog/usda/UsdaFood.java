package che.glucosemonitorbe.service.nutrition.catalog.usda;

import che.glucosemonitorbe.service.nutrition.catalog.NutrientValues;

/** One accepted USDA FoodData Central generic-food hit. */
public record UsdaFood(long fdcId, String description, String category, NutrientValues per100g) {}
