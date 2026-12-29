package che.glucosemonitorbe.service.nutrition;

/**
 * One recognised food. {@code grams} is the portion. {@code massEstimated} is true when the grams
 * were not stated by the person (a typical serving or a photo estimate). {@code giEstimate} is the
 * photo model's glycemic-index guess for the item, or null; it is used only when the catalog has no
 * measured, legacy or borrowed GI for the food.
 */
public record FoodPortion(String name, double grams, boolean massEstimated, Double giEstimate,
                          StatedNutrition stated) {

    public FoodPortion(String name, double grams, boolean massEstimated, Double giEstimate) {
        this(name, grams, massEstimated, giEstimate, null);
    }

    /** The portion assumed when nobody gave or estimated a weight. */
    public static final double ASSUMED_PORTION_G = 150.0;

    public FoodPortion(String name, double grams, boolean massEstimated) {
        this(name, grams, massEstimated, null);
    }

    public FoodPortion(String name, double grams) {
        this(name, grams, false, null);
    }
}
