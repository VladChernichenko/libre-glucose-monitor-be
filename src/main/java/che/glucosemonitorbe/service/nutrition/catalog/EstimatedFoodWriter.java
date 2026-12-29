package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.FoodEstimator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

/** Writes a model estimate into the catalog, below every other nutrient source. */
@Slf4j
@Service
public class EstimatedFoodWriter {

    public static final String CATEGORY = "llm estimate";
    static final String SOURCE = "llm";
    /** Lower wins: USDA 10, owner tables 30, legacy seed 50. */
    static final int PRIORITY = 90;

    private final FoodCatalog catalog;
    private final FoodCatalogRepository repo;
    private final TransactionTemplate tx;

    public EstimatedFoodWriter(FoodCatalog catalog, FoodCatalogRepository repo,
                               PlatformTransactionManager txManager) {
        this.catalog = catalog;
        this.repo = repo;
        this.tx = new TransactionTemplate(txManager);
        // the caller's (note save) transaction must neither lose nor be failed by this write
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Empty on any failure: the caller still has the estimate. */
    public Optional<FoodCatalog.Match> write(String name, FoodEstimator.Estimate e) {
        try {
            Long id = tx.execute(status -> {
                long foodId = repo.insertFood(name, name, CATEGORY, e.servingG());
                double kcal = 4 * e.carbs100g() + 4 * e.protein100g() + 9 * e.fat100g() + 2 * e.fiber100g();
                repo.insertNutrient(foodId, new NutrientValues(e.carbs100g(), e.fiber100g(),
                        e.protein100g(), e.fat100g(), kcal), SOURCE, "food-estimate", PRIORITY);
                if (e.gi() != null && !repo.hasGi(foodId)) {
                    repo.insertGi(foodId, e.gi(), SOURCE, "food-estimate", "estimated", null);
                }
                repo.resolveMiss(name, foodId);
                return foodId;
            });
            catalog.reload();
            return id == null ? Optional.empty() : catalog.byFoodId(id);
        } catch (RuntimeException ex) {
            log.warn("Could not store a food estimate: {}", ex.toString());
            return Optional.empty();
        }
    }
}
