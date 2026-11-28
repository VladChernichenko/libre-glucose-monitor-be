package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFood;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Turns a catalog miss into a catalog row: looks the name up in USDA FoodData Central and writes
 * the food, nutrient row, alias and (when a similar food has one) a borrowed GI in one transaction.
 * The USDA call runs on a small daemon pool so a slow server cannot outlive the caller's deadline.
 */
@Slf4j
@Service
public class CatalogEnrichmentService {

    /** Wall-clock budget shared by several lookups. */
    public record Deadline(Instant at) {
        public static Deadline in(Duration d) {
            return new Deadline(Instant.now().plus(d));
        }

        public Duration remaining() {
            Duration left = Duration.between(Instant.now(), at);
            return left.isNegative() ? Duration.ZERO : left;
        }

        public boolean passed() {
            return !Instant.now().isBefore(at);
        }
    }

    static final int NUTRIENT_PRIORITY = 10;
    static final String NUTRIENT_SOURCE = "usda-fdc";
    private static final double TYPICAL_SERVING_G = 100;

    private final FoodCatalog catalog;
    private final FoodCatalogRepository repo;
    private final UsdaFdcClient usda;
    private final TransactionTemplate tx;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "catalog-enrichment");
                t.setDaemon(true);
                return t;
            });

    public CatalogEnrichmentService(FoodCatalog catalog, FoodCatalogRepository repo,
                                    UsdaFdcClient usda, PlatformTransactionManager txManager) {
        this.catalog = catalog;
        this.repo = repo;
        this.usda = usda;
        this.tx = new TransactionTemplate(txManager);
        executor.allowCoreThreadTimeOut(true);
    }

    public Optional<FoodCatalog.Match> enrich(String name, Deadline deadline) {
        if (name == null || name.isBlank()) return Optional.empty();
        FoodCatalog.Match existing = catalog.find(name);
        if (existing != null) return Optional.of(existing);
        if (deadline.passed() || !usda.enabled()) {
            return miss(name);
        }
        try {
            Optional<UsdaFood> hit = search(name, deadline);
            if (hit.isEmpty()) return miss(name);
            Long id = write(name, hit.get());
            if (id == null) return miss(name);
            catalog.reload(); // only after commit
            return catalog.byFoodId(id);
        } catch (RuntimeException e) {
            log.warn("Catalog enrichment for '{}' failed: {}", name, e.getClass().getSimpleName());
            return miss(name);
        }
    }

    private Optional<UsdaFood> search(String name, Deadline deadline) {
        Duration budget = deadline.remaining();
        Future<Optional<UsdaFood>> call;
        try {
            call = executor.submit(() -> usda.searchGeneric(name, budget));
        } catch (RejectedExecutionException e) {
            return Optional.empty();
        }
        try {
            return call.get(budget.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            log.warn("USDA enrichment for '{}' exceeded its deadline", name);
            return Optional.empty();
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            log.warn("USDA enrichment for '{}' failed: {}", name, e.getCause().getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Long write(String name, UsdaFood food) {
        String canonical = canonical(food.description());
        if (canonical.isEmpty()) return null;
        return tx.execute(status -> {
            long id = repo.insertFood(canonical, name, food.category(), TYPICAL_SERVING_G);
            repo.insertNutrient(id, food.per100g(), NUTRIENT_SOURCE, String.valueOf(food.fdcId()),
                    NUTRIENT_PRIORITY);
            repo.addAlias(name, id);
            BorrowedGiResolver.findDonor(canonical, food.category(), catalog.all())
                    .filter(d -> d.gi() != null)
                    .ifPresent(d -> repo.insertGi(id, d.gi(), "borrowed-from:" + d.foodId(),
                            String.valueOf(food.fdcId()), "borrowed", d.foodId()));
            repo.resolveMiss(name, id);
            return id;
        });
    }

    private Optional<FoodCatalog.Match> miss(String name) {
        try {
            repo.recordMiss(name);
        } catch (RuntimeException e) {
            log.warn("Could not record catalog miss '{}': {}", name, e.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    /** "Quinoa, cooked" becomes "quinoa". */
    static String canonical(String description) {
        if (description == null) return "";
        int comma = description.indexOf(',');
        String head = comma < 0 ? description : description.substring(0, comma);
        return head.toLowerCase(Locale.ROOT).trim();
    }
}
