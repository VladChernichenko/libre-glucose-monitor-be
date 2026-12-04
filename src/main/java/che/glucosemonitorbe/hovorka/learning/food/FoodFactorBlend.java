package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;

import java.util.List;
import java.util.function.Function;

/** Carb-weighted blend of per-food factors: speed geometric, strength arithmetic. */
public final class FoodFactorBlend {

    private FoodFactorBlend() {
    }

    /**
     * @param applied returns the applied factor for a food key, or null for none; a null key is neutral
     * @return {@link FoodFactor#NEUTRAL} itself when no share has an applied factor or carbs sum to <= 0
     */
    public static FoodFactor blend(List<FoodShare> shares, Function<String, FoodFactor> applied) {
        double total = 0;
        for (FoodShare s : shares) {
            total += s.carbs();
        }
        if (!(total > 0)) {
            return FoodFactor.NEUTRAL;
        }
        double logSpeed = 0;
        double strength = 0;
        boolean any = false;
        for (FoodShare s : shares) {
            FoodFactor f = s.foodKey() == null ? null : applied.apply(s.foodKey());
            if (f != null) {
                any = true;
            } else {
                f = FoodFactor.NEUTRAL;
            }
            double w = s.carbs() / total;
            logSpeed += w * Math.log(f.speed());
            strength += w * f.strength();
        }
        return any ? new FoodFactor(Math.exp(logSpeed), strength) : FoodFactor.NEUTRAL;
    }
}
