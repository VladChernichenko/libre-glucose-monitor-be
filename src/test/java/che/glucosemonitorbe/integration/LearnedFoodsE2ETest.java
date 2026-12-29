package che.glucosemonitorbe.integration;

import che.glucosemonitorbe.ai.LlmGatewayService;
import che.glucosemonitorbe.assistant.chat.IntentClassifier;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.FoodPortion;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A protein bar typed with its numbers, then recalled by name; an unknown food estimated once. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class LearnedFoodsE2ETest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
            .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @MockitoBean private LlmGatewayService llm;

    @Autowired private IntentClassifier classifier;
    @Autowired private FoodCompositionService composition;
    @Autowired private FoodCatalog catalog;
    @Autowired private UserRepository users;

    private UUID newUser() {
        String name = "food_" + UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(User.builder().username(name).email(name + "@example.test")
                .password("x").fullName("Food Test").role(User.Role.USER).build()).getId();
    }

    @Test
    void typedNumbersBecomeThePersonsProduct() {
        UUID user = newUser();
        when(llm.completeJson(anyString())).thenReturn("{\"intent\":\"MEAL_PREP\",\"items\":[{\"name\":\"zorblax bar\","
                + "\"grams\":50,\"carbs\":2.5,\"protein\":16.5,\"fat\":7.5,\"fiber\":12.3}]}");
        IntentClassifier.FoodItem item = classifier.classify("Zorblax bar 2,5g carbs").items().get(0);

        composition.compose(user, List.of(new FoodPortion(item.name(), item.grams(), false, null, item.stated())));
        composition.compose(user, List.of(new FoodPortion("zorblax bar", 0, true)));
        NutritionSnapshot recalled = composition.compose(user, List.of(new FoodPortion("zorblax bar", 100)));

        assertEquals(5.0, recalled.getTotalCarbs(), 0.05);
        assertEquals("USER_FOOD", recalled.getSource());
        assertEquals("UNMATCHED", composition.compose(newUser(),
                List.of(new FoodPortion("zorblax bar", 100))).getSource());
    }

    @Test
    void anUnknownFoodIsAskedOnceAndStoredInTheCatalog() {
        when(llm.completeJson(anyString())).thenReturn("{\"food\":true,\"carbs\":40,\"fiber\":5,\"protein\":20,"
                + "\"fat\":10,\"servingGrams\":60,\"gi\":45}");

        composition.compose(newUser(), List.of(new FoodPortion("quibblefruit", 100)));
        NutritionSnapshot again = composition.compose(newUser(), List.of(new FoodPortion("quibblefruit", 100)));

        assertNotNull(catalog.findExact("quibblefruit"));
        assertEquals(40.0, again.getTotalCarbs(), 0.05);
        assertEquals("LLM_ESTIMATE", again.getSource());
        verify(llm, times(1)).completeJson(anyString());
    }
}
