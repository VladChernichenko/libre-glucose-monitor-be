package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFood;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
 *
 * <p>Callers (note saves) are often inside their own transaction. The USDA wait happens before any
 * write, and every write here (food rows and miss bookkeeping) runs in its own
 * {@code REQUIRES_NEW} transaction, so a failure cannot mark the caller's transaction rollback-only
 * and the caller's rollback cannot undo a committed catalog row. {@link #enrich} never throws.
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
    private static final int MAX_NAME_LENGTH = 200;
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
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        executor.allowCoreThreadTimeOut(true);
    }

    /** Never throws: any failure is logged and reported as no match. */
    public Optional<FoodCatalog.Match> enrich(String name, Deadline deadline) {
        try {
            return enrichOrThrow(name, deadline);
        } catch (RuntimeException e) {
            log.warn("Catalog enrichment for '{}' failed: {}", FoodNameTokens.loggable(name), e.toString());
            return Optional.empty();
        }
    }

    private Optional<FoodCatalog.Match> enrichOrThrow(String name, Deadline deadline) {
        if (name == null || name.isBlank()) return Optional.empty();
        // exact only: a part-of-the-name guess ("dried apricots" → apricot) must not stop the USDA lookup
        FoodCatalog.Match existing = catalog.findExact(name);
        if (existing != null) return Optional.of(existing);
        if (deadline.passed() || !usda.enabled()) {
            return miss(name, false);
        }
        Optional<UsdaFood> hit;
        try {
            hit = search(name, deadline);
        } catch (RejectedExecutionException e) {
            log.warn("USDA enrichment for '{}' skipped: executor saturated", FoodNameTokens.loggable(name));
            return Optional.empty();
        }
        if (hit.isEmpty()) return miss(name, true);
        Long id;
        try {
            id = write(name, hit.get());
        } catch (RuntimeException e) {
            log.warn("Catalog enrichment write for '{}' failed: {}", FoodNameTokens.loggable(name), e.toString());
            return miss(name, true);
        }
        if (id == null) return miss(name, true);
        try {
            catalog.reload(); // only after the REQUIRES_NEW write committed
        } catch (RuntimeException e) {
            // the food is committed; do not record a miss for it
            log.warn("Catalog reload after enriching '{}' failed: {}", FoodNameTokens.loggable(name), e.toString());
            return Optional.empty();
        }
        return catalog.byFoodId(id);
    }

    /** Throws {@link RejectedExecutionException} when the pool is saturated. */
    private Optional<UsdaFood> search(String name, Deadline deadline) {
        Duration budget = deadline.remaining();
        Future<Optional<UsdaFood>> call = executor.submit(() -> usda.searchGeneric(name, budget));
        try {
            return call.get(budget.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            cancel(call);
            log.warn("USDA enrichment for '{}' exceeded its deadline", FoodNameTokens.loggable(name));
            return Optional.empty();
        } catch (InterruptedException e) {
            cancel(call);
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            // class name only: messages may echo the request URI (and the API key)
            log.warn("USDA enrichment for '{}' failed: {}", FoodNameTokens.loggable(name),
                    e.getCause().getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** Cancels and, if it never started, drops the task from the queue (ThreadPoolExecutor has no remove-on-cancel). */
    private void cancel(Future<?> call) {
        call.cancel(true);
        executor.remove((Runnable) call);
    }

    private Long write(String name, UsdaFood food) {
        // The full USDA description is the identity: its first segment would merge distinct foods
        // ("Rice, brown, ..." into "rice") and its priority-10 nutrients would override the existing row.
        String canonical = canonical(food.description());
        if (canonical.isEmpty()) return null;
        return tx.execute(status -> {
            long id = repo.insertFood(canonical, name, food.category(), TYPICAL_SERVING_G);
            repo.insertNutrient(id, food.per100g(), NUTRIENT_SOURCE, String.valueOf(food.fdcId()),
                    NUTRIENT_PRIORITY);
            repo.addAlias(name, id);
            if (!repo.hasGi(id)) {
                BorrowedGiResolver.findDonor(canonical, food.category(), catalog.all())
                        .filter(d -> d.gi() != null && d.foodId() != id)
                        .ifPresent(d -> repo.insertGi(id, d.gi(), "borrowed-from:" + d.foodId(),
                                String.valueOf(food.fdcId()), "borrowed", d.foodId()));
            }
            repo.resolveMiss(key(name), id);
            return id;
        });
    }

    /** {@code attempted}: USDA was actually asked; an untried miss does not count an attempt. */
    private Optional<FoodCatalog.Match> miss(String name, boolean attempted) {
        try {
            tx.executeWithoutResult(status -> {
                if (attempted) repo.recordMiss(key(name));
                else repo.recordUntriedMiss(key(name));
            });
        } catch (RuntimeException e) {
            log.warn("Could not record catalog miss '{}': {}", FoodNameTokens.loggable(name), e.toString());
        }
        return Optional.empty();
    }

    private static String key(String name) {
        String n = name.trim();
        return n.length() > MAX_NAME_LENGTH ? n.substring(0, MAX_NAME_LENGTH) : n;
    }

    /** The lowercase, trimmed full USDA description ("Quinoa, cooked" becomes "quinoa, cooked"). */
    static String canonical(String description) {
        return description == null ? "" : description.toLowerCase(Locale.ROOT).trim();
    }
}
