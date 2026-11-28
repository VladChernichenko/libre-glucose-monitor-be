package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService.Deadline;
import che.glucosemonitorbe.service.nutrition.catalog.usda.UsdaFdcClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Nightly catalog upkeep: retries foods that earlier lookups missed (USDA enabled only) and moves
 * borrowed GIs to a better donor when the catalog has gained one. Measured GI replacing a borrowed
 * one is the importer's job, not this one's.
 */
@Slf4j
@Component
public class CatalogEnrichmentJob {

    static final int MAX_ATTEMPTS = 5;
    static final int MISS_LIMIT = 200;
    static final Duration PER_NAME_BUDGET = Duration.ofSeconds(10);

    private final CatalogEnrichmentService enrichment;
    private final FoodCatalogRepository repo;
    private final FoodCatalog catalog;
    private final UsdaFdcClient usda;

    public CatalogEnrichmentJob(CatalogEnrichmentService enrichment, FoodCatalogRepository repo,
                                FoodCatalog catalog, UsdaFdcClient usda) {
        this.enrichment = enrichment;
        this.repo = repo;
        this.catalog = catalog;
        this.usda = usda;
    }

    @Scheduled(cron = "${app.food-catalog.enrichment-cron:0 30 3 * * *}")
    public void runNightly() {
        int retried = 0;
        int upgraded = 0;
        try {
            retried = retryMisses();
        } catch (RuntimeException e) {
            log.error("Catalog miss retry failed: {}", e.toString());
        }
        try {
            upgraded = upgradeBorrowedGi();
        } catch (RuntimeException e) {
            log.error("Borrowed GI upgrade failed: {}", e.toString());
        }
        log.info("Catalog nightly enrichment: {} misses resolved, {} borrowed GIs upgraded", retried, upgraded);
    }

    /** Returns the number of misses that now have a catalog row. */
    int retryMisses() {
        if (!usda.enabled()) return 0;
        int resolved = 0;
        for (String name : repo.pendingMisses(MAX_ATTEMPTS, MISS_LIMIT)) {
            try {
                if (enrichment.enrich(name, Deadline.in(PER_NAME_BUDGET)).isPresent()) resolved++;
            } catch (RuntimeException e) {
                log.warn("Retry of catalog miss '{}' failed: {}", name, e.toString());
            }
        }
        return resolved;
    }

    /** Returns the number of borrowed GIs whose donor changed. */
    int upgradeBorrowedGi() {
        List<Match> all = catalog.all();
        int changed = 0;
        for (Match food : all) {
            if (!"borrowed".equals(food.giKind())) continue;
            List<Match> candidates = all.stream().filter(c -> c.foodId() != food.foodId()).toList();
            Optional<Match> donor = BorrowedGiResolver.findDonor(food.name(), food.category(), candidates);
            if (donor.isEmpty() || donor.get().gi() == null) continue;
            if (donor.get().name().equals(food.giBorrowedFrom())) continue;
            repo.replaceBorrowedGi(food.foodId(), donor.get().gi(), donor.get().foodId());
            changed++;
        }
        if (changed > 0) catalog.reload();
        return changed;
    }
}
