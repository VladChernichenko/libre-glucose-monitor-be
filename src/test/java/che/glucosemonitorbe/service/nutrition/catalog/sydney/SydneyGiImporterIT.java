package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null"})
class SydneyGiImporterIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired private SydneyGiImporter importer;
    @Autowired private FoodCatalog catalog;
    @MockitoSpyBean private FoodCatalogRepository repo;
    @Autowired private JdbcTemplate jdbc;

    private Path fixture() throws Exception {
        return new ClassPathResource("food/sydney-gi-fixture.csv").getFile().toPath();
    }

    private long sydneyRows() {
        return jdbc.queryForObject("select count(*) from food_gi where gi_source = 'sydney-gi'", Long.class);
    }

    @Test
    void matchedFoodsGetMeasuredMedian() throws Exception {
        importer.importFile(fixture());
        var grape = catalog.find("grape");
        assertThat(grape.gi()).isEqualTo(52.5);
        assertThat(grape.giKind()).isEqualTo("measured");
    }

    @Test
    void unmatchedRowsAreStaged() throws Exception {
        var report = importer.importFile(fixture());
        assertThat(report.read()).isEqualTo(4);
        assertThat(report.rejected()).isZero();
        assertThat(jdbc.queryForList("""
                select matched_food_id from food_gi_staging
                where source = 'sydney-gi' and name = 'Wattleseed damper'""", Long.class))
                .singleElement().isNull();
        assertThat(jdbc.queryForObject("""
                select count(*) from food_gi_staging
                where source = 'sydney-gi' and name = 'Grape' and matched_food_id is not null""",
                Long.class)).isEqualTo(2L);
    }

    @Test
    void secondRunIsIdempotent() throws Exception {
        importer.importFile(fixture());
        long before = sydneyRows();
        importer.importFile(fixture());
        assertThat(sydneyRows()).isEqualTo(before);
        assertThat(catalog.find("grape").gi()).isEqualTo(52.5);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi_staging where source = 'sydney-gi'", Long.class))
                .isEqualTo(4L);
    }

    @Test
    void measuredReplacesBorrowed() throws Exception {
        long grapeId = catalog.find("grape").foodId();
        long carrotId = catalog.find("carrot").foodId();
        repo.insertGi(grapeId, 30, "borrowed-test", "b1", "borrowed", carrotId);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi where food_id = ? and kind = 'borrowed'", Long.class, grapeId))
                .isEqualTo(1L);
        long carrotBorrowed = carrotId; // carrot is not matched by the fixture
        repo.insertGi(carrotBorrowed, 40, "borrowed-test", "b2", "borrowed", grapeId);
        importer.importFile(fixture());
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi where food_id = ? and kind = 'borrowed'", Long.class, grapeId))
                .isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi where food_id = ? and kind = 'borrowed'", Long.class, carrotBorrowed))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi where food_id = ? and kind = 'measured'", Long.class, grapeId))
                .isGreaterThan(0L);
    }

    @Test
    void failureMidImportRollsEverythingBack() throws Exception {
        jdbc.update("delete from food_gi where gi_source = 'sydney-gi'");
        jdbc.update("delete from food_gi_staging where source = 'sydney-gi'");
        // fixture has two matched rows (grape x2); fail on the second insertGi
        doCallRealMethod().doThrow(new IllegalStateException("boom"))
                .when(repo).insertGi(anyLong(), anyDouble(), anyString(), anyString(), anyString(), any());

        assertThatThrownBy(() -> importer.importFile(fixture())).hasMessageContaining("boom");

        assertThat(sydneyRows()).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from food_gi_staging where source = 'sydney-gi'", Long.class)).isZero();
    }
}
