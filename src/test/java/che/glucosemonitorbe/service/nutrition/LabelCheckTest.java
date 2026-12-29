package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.ai.QwenGatewayService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LabelCheckTest {

    private static final String SHAKE =
            "{\"columns\":[{\"basisGrams\":25,\"kcal\":90,\"carbs\":13,\"protein\":5,\"fat\":0.5,\"fiber\":3.5}]}";
    private static final String MADE_UP =
            "{\"columns\":[{\"basisGrams\":100,\"kcal\":46,\"carbs\":5.5,\"protein\":5,\"fat\":0.5,\"fiber\":1.5}]}";

    private final QwenGatewayService gateway = mock(QwenGatewayService.class);

    private StatedNutrition read() {
        return LabelCheck.read(gateway, new ObjectMapper(), List.of("data:image/jpeg;base64,AQ=="), "protein shake");
    }

    @Test
    void takesTheNumbersTwoReadsAgreeOn() throws Exception {
        when(gateway.analyzeLabelSync(any(), anyString())).thenReturn(SHAKE, "```json\n" + SHAKE + "\n```");
        assertEquals(13.0, read().carbs());
        verify(gateway, times(2)).analyzeLabelSync(any(), anyString());
    }

    @Test
    void refusesWhenTheReadsDiffer() throws Exception {
        when(gateway.analyzeLabelSync(any(), anyString())).thenReturn(SHAKE, MADE_UP);
        assertSame(StatedNutrition.UNREADABLE, read());
    }

    private static final String NO_TABLE = "{\"netGrams\":0,\"columns\":[]}";

    /** A plate of pizza: the first model may still announce a label, both label reads find none. */
    @Test
    void aPhotoWithoutATableHasNoLabelAtAll() throws Exception {
        when(gateway.analyzeLabelSync(any(), anyString())).thenReturn(NO_TABLE, NO_TABLE);
        assertNull(read());
    }

    @Test
    void refusesWhenOnlyOneReadSeesATable() throws Exception {
        when(gateway.analyzeLabelSync(any(), anyString())).thenReturn(SHAKE, NO_TABLE);
        assertSame(StatedNutrition.UNREADABLE, read());
    }

    @Test
    void refusesWhenARequestFails() throws Exception {
        when(gateway.analyzeLabelSync(any(), anyString())).thenReturn(SHAKE).thenThrow(new RuntimeException("404"));
        assertSame(StatedNutrition.UNREADABLE, read());
    }
}
