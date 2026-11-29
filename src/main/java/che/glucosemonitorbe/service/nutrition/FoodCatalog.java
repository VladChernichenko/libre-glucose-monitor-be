package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Postgres-backed catalog of per-100 g macros and glycemic index, served from an in-memory
 * index that is built at startup and rebuilt by {@link #reload()}.
 *
 * <p>Lookups use an in-memory alias index that also registers English plurals of each stored
 * alias ({@code grape} → {@code grapes}, {@code tomato} → {@code tomatoes}). That is preferred
 * over SQL {@code LIKE}/{@code FTS}: substring search matches the wrong foods (grape juice,
 * grapeseed oil) and is unsafe for carb dosing.
 */
@Component
public class FoodCatalog {

    private final FoodCatalogRepository repository;
    private volatile FoodCatalogIndex index;

    @Autowired
    public FoodCatalog(FoodCatalogRepository repository) {
        this.repository = repository;
        reload();
    }

    /** Fixed-index catalog for tests; {@link #reload()} is unsupported. */
    public FoodCatalog(FoodCatalogIndex index) {
        this.repository = null;
        this.index = index;
    }

    /**
     * Rebuilds the in-memory index from the database; readers keep the old index until swapped.
     * Synchronized so a slower, earlier reload cannot swap in an older snapshot after a newer one.
     */
    public synchronized void reload() {
        if (repository == null) {
            throw new IllegalStateException("This catalog was built from a fixed index");
        }
        index = FoodCatalogIndex.of(repository.loadAll());
    }

    /**
     * Per-100 g row for an exact alias, a generated plural/singular form, a "with"/"and"/comma
     * segment (vision often returns "barley with onions and meat"), the label's last word, or
     * that word's variants. Null when nothing matches.
     */
    /** {@code food_gi.gi_source} of an LLM-estimated GI row. */
    public static final String LLM_GI_SOURCE = "llm";
    static final String LLM_GI_REF = "photo-estimate";

    /**
     * Stores LLM-estimated GIs (food id → GI) as {@code kind='estimated'} rows and reloads the index
     * once, so each food is estimated only once. A fixed-index (test) catalog does nothing.
     */
    public void cacheEstimatedGi(Map<Long, Double> giByFoodId) {
        if (repository == null || giByFoodId == null || giByFoodId.isEmpty()) return;
        giByFoodId.forEach((foodId, gi) ->
                repository.insertGi(foodId, gi, LLM_GI_SOURCE, LLM_GI_REF, "estimated", null));
        reload();
    }

    public Match find(String label) {
        return index.find(label);
    }

    /** Alias and plural/singular variants only; no segment or last-word splitting. */
    public Match findExact(String label) {
        return index.findExact(label);
    }

    public Optional<Match> byFoodId(long id) {
        return index.byFoodId(id);
    }

    public List<Match> all() {
        return index.all();
    }

    static List<String> englishPlurals(String alias) {
        return FoodCatalogIndex.englishPlurals(alias);
    }

    public record Match(long foodId, String name, String category, double carbs100g,
                        double fiber100g, double protein100g, double fat100g, double kcal100g,
                        Double gi, String giKind, String giSource, String giBorrowedFrom,
                        Double densityGcm3, double typicalServingG) {}
}
