package che.glucosemonitorbe.service.nutrition.catalog;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FoodNameTokensTest {

    @Test
    void lowercasesAndKeepsWordsOfThreeLettersOrMore() {
        assertEquals(List.of("chicken", "breast"), FoodNameTokens.tokens("Chicken, Breast (a)", false));
    }

    @Test
    void dropsPrepWordsOnlyWhenAsked() {
        assertEquals(List.of("carrot", "boiled"), FoodNameTokens.tokens("Carrot boiled", false));
        assertEquals(List.of("carrot"), FoodNameTokens.tokens("Carrot boiled", true));
    }

    @Test
    void nullYieldsEmpty() {
        assertEquals(List.of(), FoodNameTokens.tokens(null, true));
    }

    @Test
    void loggableReplacesLineBreaksAndControlCharacters() {
        assertEquals("rice  FAKE LOG LINE x", FoodNameTokens.loggable("rice\r\nFAKE LOG LINE\u0007x"));
        assertEquals("a b", FoodNameTokens.loggable("a\u2028b"));
    }
}
