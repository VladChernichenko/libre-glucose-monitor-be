package che.glucosemonitorbe;

import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
class GlucoseMonitorBeApplicationTests {

    // Flyway is off here (no catalog tables on H2), so the catalog loads from an empty mock.
    @MockitoBean
    FoodCatalogRepository foodCatalogRepository;

    @Test
    void contextLoads() {
    }

}
