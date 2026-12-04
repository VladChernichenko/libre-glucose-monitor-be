package che.glucosemonitorbe.assistant.mealplan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.json.JsonTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The card payload ({@code objectMapper.valueToTree(plan)}) with switches off is unchanged by the personal curve. */
@JsonTest
class PauseChoiceJsonTest {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void choiceWithoutPersonalFoodHasNoPersonalFoodIdKey() {
        JsonNode card = objectMapper.valueToTree(new PauseChoice(10, List.of(), 8.1, 5.2, "Eat now."));

        assertThat(card.has("personalFoodId")).isFalse();
        assertThat(card.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("pauseMinutes", "curve", "peak", "min", "reason", "inFlight");
    }

    @Test
    void choiceWithPersonalFoodKeepsItsId() {
        JsonNode card = objectMapper.valueToTree(new PauseChoice(20, List.of(), 8.1, 5.2, "r", false, 7L));

        assertThat(card.get("personalFoodId").asLong()).isEqualTo(7L);
    }
}
