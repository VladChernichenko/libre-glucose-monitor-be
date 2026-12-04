package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Builds a meal's food carb shares from its breakdown and picks the main food. */
public final class FoodShares {

    private FoodShares() {
    }

    /** Breakdown items with finite carbs > 0; key is the catalog food id or null. */
    public static List<FoodShare> of(NutritionSnapshot s) {
        List<FoodShare> out = new ArrayList<>();
        if (s == null || s.getFoodMassBreakdown() == null) {
            return out;
        }
        for (NutritionSnapshot.FoodMassBreakdown b : s.getFoodMassBreakdown()) {
            if (b == null) {
                continue;
            }
            double c = b.getCarbs();
            if (Double.isFinite(c) && c > 0) {
                out.add(new FoodShare(b.getFoodId() == null ? null : String.valueOf(b.getFoodId()), c));
            }
        }
        return out;
    }

    /**
     * Sums carbs per food key, then returns the keyed food holding at least {@code minFraction}
     * of all shares' carbs (keyed and unkeyed). Unkeyed carbs can never be the main food.
     */
    public static Optional<FoodShare> main(List<FoodShare> shares, double minFraction) {
        double total = 0;
        Map<String, Double> byKey = new LinkedHashMap<>();
        for (FoodShare s : shares) {
            total += s.carbs();
            if (s.foodKey() != null) {
                byKey.merge(s.foodKey(), s.carbs(), Double::sum);
            }
        }
        if (!(total > 0)) {
            return Optional.empty();
        }
        FoodShare best = null;
        for (Map.Entry<String, Double> e : byKey.entrySet()) {
            if (best == null || e.getValue() > best.carbs()) {
                best = new FoodShare(e.getKey(), e.getValue());
            }
        }
        return best != null && best.carbs() >= minFraction * total ? Optional.of(best) : Optional.empty();
    }
}
