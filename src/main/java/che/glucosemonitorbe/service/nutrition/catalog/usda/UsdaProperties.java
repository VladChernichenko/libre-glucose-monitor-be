package che.glucosemonitorbe.service.nutrition.catalog.usda;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** USDA FoodData Central settings; the API key comes only from the USDA_FDC_API_KEY env var. */
@Configuration
@ConfigurationProperties(prefix = "app.usda")
@Data
public class UsdaProperties {
    private String apiKey = "";
    private String baseUrl = "https://api.nal.usda.gov/fdc/v1";
}
