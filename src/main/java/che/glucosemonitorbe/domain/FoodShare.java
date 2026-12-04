package che.glucosemonitorbe.domain;

/** Carbs one food contributes to a meal; {@code foodKey} is null when the item has no catalog id. */
public record FoodShare(String foodKey, double carbs) {
}
