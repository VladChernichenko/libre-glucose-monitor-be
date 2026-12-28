package che.glucosemonitorbe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/** The web client generates its types from /v3/api-docs, so the dashboard response must be in it. */
@SpringBootTest(properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
class GlucoseCalculationsOpenApiTest {

    @MockitoBean FoodCatalogRepository foodCatalogRepository;
    @Autowired WebApplicationContext wac;

    @Test
    void calculationResponseAndCoefficientsVerificationAreInTheSchema() throws Exception {
        // No security filters: this reads the generated document, not the endpoint's auth.
        String body = MockMvcBuilders.webAppContextSetup(wac).build()
                .perform(MockMvcRequestBuilders.get("/v3/api-docs"))
                .andReturn().getResponse().getContentAsString();
        JsonNode doc = new ObjectMapper().readTree(body);
        JsonNode schemas = doc.at("/components/schemas");

        assertThat(schemas.at("/GlucoseCalculationsResponse/properties/coefficientsVerification").isMissingNode())
                .as("coefficientsVerification in GlucoseCalculationsResponse").isFalse();
        assertThat(schemas.at("/CoefficientsVerificationDTO/properties/active/type").asText()).isEqualTo("boolean");
        assertThat(schemas.at("/GlucoseCalculationsEnvelope/properties/data/$ref").asText())
                .endsWith("/GlucoseCalculationsResponse");

        for (String method : new String[] {"post", "get"}) {
            assertThat(doc.at("/paths/~1api~1glucose-calculations~1/" + method
                    + "/responses/200/content/*~1*/schema/$ref").asText())
                    .as(method + " 200 response").endsWith("/GlucoseCalculationsEnvelope");
        }
    }
}
