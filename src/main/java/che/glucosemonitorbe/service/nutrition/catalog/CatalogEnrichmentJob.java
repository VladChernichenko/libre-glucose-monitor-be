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
    static final Duration RUN_BUDGET = Duration.ofMinutes(20);
    /** A donor GI that moved by more than this (e.g. legacy 70 to measured 52) is copied again. */
    static final double GI_EPSILON = 0.05;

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
        Deadline overall = Deadline.in(RUN_BUDGET);
        List<String> pending = repo.pendingMisses(MAX_ATTEMPTS, MISS_LIMIT);
        for (int i = 0; i < pending.size(); i++) {
            if (overall.passed()) {
                log.warn("Catalog miss retry hit its {} cap; {} names left for the next run",
                        RUN_BUDGET, pending.size() - i);
                break;
            }
            String name = pending.get(i);
            try {
                Optional<Match> hit = enrichment.enrich(name, Deadline.in(PER_NAME_BUDGET));
                if (hit.isPresent()) {
                    // enrich() returns early, without resolving, when the catalog already knows the name
                    repo.resolveMiss(name, hit.get().foodId());
                    resolved++;
                }
            } catch (RuntimeException e) {
                log.warn("Retry of catalog miss '{}' failed: {}", FoodNameTokens.loggable(name), e.toString());
            }
        }
        return resolved;
    }

    /**
     * Returns the number of borrowed GIs whose donor, or the donor's GI value, changed. A food with only
     * an LLM-estimated GI borrows as soon as a similar donor exists: a borrowed GI wins over an estimate.
     */
    int upgradeBorrowedGi() {
        List<Match> all = catalog.all();
        int changed = 0;
        for (Match food : all) {
            if (!"borrowed".equals(food.giKind()) && !"estimated".equals(food.giKind())) continue;
            List<Match> candidates = all.stream().filter(c -> c.foodId() != food.foodId()).toList();
            Optional<Match> donor = BorrowedGiResolver.findDonor(food.name(), food.category(), candidates);
            if (donor.isEmpty() || donor.get().gi() == null) continue;
            boolean sameDonor = donor.get().name().equals(food.giBorrowedFrom());
            boolean sameGi = food.gi() != null && Math.abs(donor.get().gi() - food.gi()) <= GI_EPSILON;
            if (sameDonor && sameGi) continue;
            repo.replaceBorrowedGi(food.foodId(), donor.get().gi(), donor.get().foodId());
            changed++;
        }
        if (changed > 0) catalog.reload();
        return changed;
    }
}
