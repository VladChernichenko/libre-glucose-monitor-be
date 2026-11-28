package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * Runs the Sydney GI import at startup when {@code app.food-catalog.sydney-gi-file} is set. A failed
 * import is logged as an error and never stops the application from starting.
 */
@Component
@ConditionalOnProperty("app.food-catalog.sydney-gi-file")
public class SydneyGiImportRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SydneyGiImportRunner.class);

    private final SydneyGiImporter importer;
    private final String file;

    public SydneyGiImportRunner(SydneyGiImporter importer,
                                @Value("${app.food-catalog.sydney-gi-file}") String file) {
        this.importer = importer;
        this.file = file;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (file == null || file.isBlank()) {
            log.warn("app.food-catalog.sydney-gi-file is blank; skipping Sydney GI import");
            return;
        }
        try {
            log.info("Sydney GI import from {}: {}", file, importer.importFile(Path.of(file)));
        } catch (Exception e) {
            log.error("Sydney GI import from {} failed; starting without it", file, e);
        }
    }
}
