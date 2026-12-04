package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;

import java.util.Map;

/**
 * Rescales a user's fitted food factors so that, over the last 90 days of carbs, the person-wide mean
 * stays neutral: the twin already carries the overall level and speed, food factors only describe
 * differences between foods. Strength uses the carb-weighted arithmetic mean and speed the carb-weighted
 * geometric mean; every gram not eaten as a fitted food counts at 1.0.
 */
public final class FoodFactorNormalizer {

    private FoodFactorNormalizer() {
    }

    /** The person-wide means of the fitted factors; dividing by them makes those means 1.0. */
    public record Normalization(double strengthDivisor, double speedDivisor) {

        public static final Normalization NONE = new Normalization(1.0, 1.0);

        /** Divide by the person-wide means, then clamp to the factor bounds. */
        public FoodFactor apply(FoodFactor fitted) {
            return new FoodFactor(fitted.speed() / speedDivisor, fitted.strength() / strengthDivisor).clamped();
        }
    }

    /**
     * @param fitted        the fitted (not yet rescaled) factor of every food with enough clean meals
     * @param carbs90ByFood grams of carbs per food key eaten over the last 90 days; missing, negative or
     *                      non-finite (NaN, infinity) counts as 0
     * @param totalCarbs90  all grams of carbs over the last 90 days; {@link Normalization#NONE} when not > 0.
     *                      When the fitted foods' grams exceed it (inconsistent inputs) they are taken as all
     *                      the carbs, so the weights never sum past 1.
     */
    public static Normalization of(Map<String, FoodFactor> fitted, Map<String, Double> carbs90ByFood,
                                   double totalCarbs90) {
        if (!(totalCarbs90 > 0)) {
            return Normalization.NONE;
        }
        double fittedCarbs = 0;
        for (String food : fitted.keySet()) {
            fittedCarbs += grams(carbs90ByFood, food);
        }
        double total = Math.max(totalCarbs90, fittedCarbs);
        double weightSum = 0;
        double strength = 0;
        double logSpeed = 0;
        for (Map.Entry<String, FoodFactor> e : fitted.entrySet()) {
            double w = grams(carbs90ByFood, e.getKey()) / total;
            weightSum += w;
            strength += w * e.getValue().strength();
            logSpeed += w * Math.log(e.getValue().speed());
        }
        strength += 1.0 - weightSum;   // every other gram at 1.0 (ln 1 = 0 adds nothing to the speed)
        return new Normalization(strength, Math.exp(logSpeed));
    }

    private static double grams(Map<String, Double> carbs90ByFood, String food) {
        Double g = carbs90ByFood.get(food);
        return g != null && Double.isFinite(g) && g > 0 ? g : 0.0;
    }
}
