package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Stages Sydney GI rows, matches them to catalog foods and writes measured GI values. */
@Service
public class SydneyGiImporter {

    private static final Logger log = LoggerFactory.getLogger(SydneyGiImporter.class);

    static final String SOURCE = "sydney-gi";
    private static final String MAPPING_RESOURCE = "/food/sydney_gi_mapping.csv";

    public record ImportReport(int read, int matched, int staged, int rejected) {}

    private final FoodCatalog catalog;
    private final FoodCatalogRepository repo;
    private final TransactionTemplate tx;

    public SydneyGiImporter(FoodCatalog catalog, FoodCatalogRepository repo,
                            PlatformTransactionManager txManager) {
        this.catalog = catalog;
        this.repo = repo;
        this.tx = new TransactionTemplate(txManager);
    }

    public ImportReport importFile(Path csv) throws IOException {
        SydneyGiCsv.ParseResult parsed;
        try (Reader in = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
            parsed = SydneyGiCsv.parse(in);
        }
        Map<String, String> mapping = loadMapping();
        parsed.rejected().forEach(r -> log.warn("Sydney GI row rejected: {}", r));
        parsed.warnings().forEach(w -> log.warn("Sydney GI: {}", w));
        // One transaction: a failure leaves the DB untouched, and the index is reloaded only after commit.
        Integer matched = tx.execute(status -> {
            int count = 0;
            for (SydneyGiRow row : parsed.rows()) {
                repo.upsertStaging(row, SOURCE);
                Long foodId = match(row, mapping);
                if (foodId == null) {
                    continue;
                }
                repo.insertGi(foodId, row.gi(), SOURCE, row.foodId(), "measured", null);
                repo.markStagingMatched(SOURCE, row.foodId(), foodId);
                repo.deleteBorrowedGi(foodId);
                count++;
            }
            return count;
        });
        catalog.reload();
        return new ImportReport(parsed.rows().size() + parsed.rejected().size(), matched,
                parsed.rows().size(), parsed.rejected().size());
    }

    private Long match(SydneyGiRow row, Map<String, String> mapping) {
        FoodCatalog.Match m = catalog.findExact(row.name());
        if (m == null && mapping.containsKey(row.foodId())) {
            m = catalog.findExact(mapping.get(row.foodId()));
        }
        return m == null ? null : m.foodId();
    }

    private Map<String, String> loadMapping() throws IOException {
        Map<String, String> map = new HashMap<>();
        try (InputStream is = SydneyGiImporter.class.getResourceAsStream(MAPPING_RESOURCE)) {
            if (is == null) {
                return map;
            }
            var records = new String(is.readAllBytes(), StandardCharsets.UTF_8).split("\\R");
            for (int i = 1; i < records.length; i++) {
                String[] p = records[i].split(",", 2);
                if (p.length == 2 && !p[0].isBlank() && !p[1].isBlank()) {
                    map.put(p[0].trim(), p[1].trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return map;
    }
}
