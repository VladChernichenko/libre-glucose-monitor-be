package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Path;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SydneyGiImportRunnerTest {

    @Test
    void blankFileDoesNothing() throws Exception {
        SydneyGiImporter importer = mock(SydneyGiImporter.class);
        new SydneyGiImportRunner(importer, "  ").run(new DefaultApplicationArguments());
        verifyNoInteractions(importer);
    }

    @Test
    void setFileRunsImport() throws Exception {
        SydneyGiImporter importer = mock(SydneyGiImporter.class);
        new SydneyGiImportRunner(importer, "/tmp/x.csv").run(new DefaultApplicationArguments());
        verify(importer).importFile(Path.of("/tmp/x.csv"));
    }
}
