package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.ai.LlmGatewayService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FoodEstimatorTest {

    private final LlmGatewayService llm = mock(LlmGatewayService.class);
    private final FoodEstimator estimator = new FoodEstimator(llm, new ObjectMapper());

    private void reply(String json) {
        when(llm.completeJson(anyString())).thenReturn(json);
    }

    @Test
    void readsAPlausibleEstimate() {
        reply("{\"food\":true,\"carbs\":5,\"fiber\":24,\"protein\":33,\"fat\":15,\"servingGrams\":50,\"gi\":30}");
        FoodEstimator.Estimate e = estimator.estimate("protein bar").orElseThrow();
        assertEquals(5, e.carbs100g());
        assertEquals(50, e.servingG());
    }

    @Test
    void rejectsWhatIsNotFoodOrCannotBeTrue() {
        reply("{\"food\":false}");
        assertTrue(estimator.estimate("felt dizzy").isEmpty());
        reply("{\"food\":true,\"carbs\":80,\"fiber\":0,\"protein\":40,\"fat\":30,\"servingGrams\":50}");
        assertTrue(estimator.estimate("x").isEmpty());
        reply("{\"food\":true,\"fiber\":0,\"protein\":4,\"fat\":3}");
        assertTrue(estimator.estimate("x").isEmpty());
        reply("not json");
        assertTrue(estimator.estimate("x").isEmpty());
    }
}
