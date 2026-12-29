package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.service.nutrition.catalog.EstimatedFoodWriter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Foods the shared tables did not have: a person's own products (label or typed numbers) and model
 * estimates, which are written into the catalog so the model is asked once.
 */
@Slf4j
@Service
public class LearnedFoods {

    /** Category of catalog rows written from a model estimate. */
    static final String ESTIMATE_CATEGORY = EstimatedFoodWriter.CATEGORY;
    /** No catalog row: a personal product, or an estimate that could not be written. */
    static final long NO_FOOD_ID = -1;

    private final UserFoodRepository userFoods;
    private final FoodEstimator estimator;
    private final EstimatedFoodWriter writer;

    @Autowired
    public LearnedFoods(UserFoodRepository userFoods, FoodEstimator estimator,
                        @Autowired(required = false) EstimatedFoodWriter writer) {
        this.userFoods = userFoods;
        this.estimator = estimator;
        this.writer = writer;
    }

    Optional<FoodCatalog.Match> own(UUID userId, String name) {
        if (userId == null) return Optional.empty();
        return userFoods.find(userId, key(name)).map(LearnedFoods::match);
    }

    /** A model estimate, stored in the shared catalog. */
    Optional<FoodCatalog.Match> estimate(String name) {
        return estimator.estimate(name).map(e -> {
            FoodCatalog.Match written = writer == null ? null : writer.write(key(name), e).orElse(null);
            return written != null ? written : new FoodCatalog.Match(NO_FOOD_ID, key(name), ESTIMATE_CATEGORY,
                    e.carbs100g(), e.fiber100g(), e.protein100g(), e.fat100g(), 0, e.gi(), "estimated",
                    "llm", null, null, e.servingG());
        });
    }

    /**
     * The food as the person's numbers describe it. Values they did not give come from {@code known}
     * (what the tables say) or, failing that, the model. The result is kept as their own product when
     * the weight the numbers refer to is known, or when they gave at least two of them: a lone carb
     * count for an unweighed dish says nothing about the food.
     */
    FoodCatalog.Match stated(UUID userId, FoodPortion item, FoodCatalog.Match known) {
        StatedNutrition s = item.stated();
        FoodCatalog.Match base = known != null ? known : own(userId, item.name()).orElse(null);
        boolean incomplete = s.count() < 4;
        boolean weighed = item.grams() > 0 && !item.massEstimated();
        if (base == null && (incomplete || (s.basisGrams() == null && !weighed))) {
            base = estimate(item.name()).orElse(null);
        }
        double basis = s.basisGrams() != null ? s.basisGrams()
                : weighed ? item.grams()
                : base != null && base.typicalServingG() > 0 ? base.typicalServingG() : 100;
        if (s.basisGrams() == null) {
            // the portion cannot weigh less than what is in it
            basis = Math.max(basis, nz(s.carbs()) + nz(s.protein()) + nz(s.fat()) + nz(s.fiber()));
        }
        double scale = 100.0 / basis;
        double serving = s.basisGrams() == null ? basis
                : s.basisGrams() != 100 ? s.basisGrams()
                // a "per 100 g" label: the package weight the photo gave is the product's portion
                : item.grams() > 0 && item.grams() != FoodPortion.ASSUMED_PORTION_G ? item.grams()
                : base != null && base.typicalServingG() > 0 ? base.typicalServingG() : 100;
        UserFoodRepository.UserFood food = new UserFoodRepository.UserFood(key(item.name()),
                value(s.carbs(), scale, base == null ? 0 : base.carbs100g()),
                value(s.fiber(), scale, base == null ? 0 : base.fiber100g()),
                value(s.protein(), scale, base == null ? 0 : base.protein100g()),
                value(s.fat(), scale, base == null ? 0 : base.fat100g()),
                serving);
        if (userId != null && (s.basisGrams() != null || weighed || s.count() >= 2)) {
            try {
                userFoods.save(userId, food);
            } catch (RuntimeException e) {
                log.warn("Could not save a user food: {}", e.toString());
            }
        }
        return match(food);
    }

    private static double value(Double stated, double scale, double fallback) {
        return stated == null ? fallback : Math.min(100, Math.max(0, stated * scale));
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static FoodCatalog.Match match(UserFoodRepository.UserFood f) {
        return new FoodCatalog.Match(NO_FOOD_ID, f.name(), "user food", f.carbs100g(), f.fiber100g(),
                f.protein100g(), f.fat100g(), 0, null, null, null, null, null, f.servingG());
    }

    private static String key(String name) {
        String k = name == null ? "" : name.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return k.length() > 200 ? k.substring(0, 200) : k;
    }
}
