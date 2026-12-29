package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.service.nutrition.FoodPortion;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The weight of pizza slices from the diameter. A picture does not give the size, and the model's guess
 * varied from 200 g to 1500 g for two slices of 45 cm, so "2 slices 45cm" is computed instead.
 */
final class PizzaSlices {

    /** A baked pizza with toppings per cm² (about 500 g at 30 cm). */
    private static final double G_PER_CM2 = 0.7;
    /** Up to this diameter a pizza is cut into 6, above it into 8 (30 cm: 6, 45 cm: 8). */
    private static final double SMALL_MAX_CM = 37.0;

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern PIECES = Pattern.compile("\\b(\\d{1,2})\\s*(slices?|pieces?|pcs|кус\\p{L}*|ломт\\p{L}*)", FLAGS);
    private static final Pattern DIAMETER = Pattern.compile("\\b(\\d{2})\\s*(cm|см)\\b", FLAGS);
    private static final Pattern WEIGHT = Pattern.compile("\\d\\s*(g|gr|grams?|г|гр|грамм\\p{L}*)\\b", FLAGS);

    private PizzaSlices() {}

    static double grams(double slices, double diameterCm) {
        int cut = diameterCm <= SMALL_MAX_CM ? 6 : 8;
        return slices * Math.PI * diameterCm * diameterCm / 4.0 * G_PER_CM2 / cut;
    }

    /**
     * The recognised foods with the pizza reweighed when the text sent with the photo gives both the number
     * of slices and the diameter. A typed or scale weight stands.
     */
    static List<FoodPortion> apply(List<FoodPortion> foods, String description) {
        if (description == null || WEIGHT.matcher(description).find()) return foods;
        Matcher pieces = PIECES.matcher(description);
        Matcher diameter = DIAMETER.matcher(description);
        if (!pieces.find() || !diameter.find() || foods.stream().filter(PizzaSlices::estimatedPizza).count() != 1) {
            return foods;
        }
        double grams = grams(Integer.parseInt(pieces.group(1)), Integer.parseInt(diameter.group(1)));
        if (grams <= 0) return foods;
        return foods.stream().map(f -> estimatedPizza(f)
                ? new FoodPortion(f.name(), grams, true, f.giEstimate(), f.stated()) : f).toList();
    }

    private static boolean estimatedPizza(FoodPortion f) {
        return f.massEstimated() && f.name().toLowerCase(Locale.ROOT).contains("pizza");
    }
}
