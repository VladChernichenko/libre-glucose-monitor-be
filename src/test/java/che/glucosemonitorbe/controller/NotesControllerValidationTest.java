package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.NoteDto;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.exception.GlobalExceptionHandler;
import che.glucosemonitorbe.service.NoteNutritionPreparer;
import che.glucosemonitorbe.service.NotesService;
import che.glucosemonitorbe.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Impossible note values are refused with 400 before they reach IOB, COB or the forecast (review S2). */
@ExtendWith(MockitoExtension.class)
class NotesControllerValidationTest {

    @Mock NotesService notesService;
    @Mock UserService userService;
    @Mock NoteNutritionPreparer noteNutritionPreparer;

    private final UUID userId = UUID.randomUUID();
    private final UUID noteId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        lenient().when(userService.getUserByUsername("alice"))
                .thenReturn(UserDto.builder().id(userId).username("alice").build());
        mockMvc = MockMvcBuilders.standaloneSetup(new NotesController(notesService, userService, noteNutritionPreparer))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static String create(String extra) {
        return "{\"timestamp\":\"2027-01-01T12:00:00\",\"carbsGrams\":30,\"insulinUnits\":3,\"meal\":\"Lunch\"" + extra + "}";
    }

    @ParameterizedTest(name = "create refuses {0}")
    @ValueSource(strings = {
            ",\"carbsGrams\":-5", ",\"carbsGrams\":301", ",\"insulinUnits\":-1", ",\"insulinUnits\":500",
            ",\"glucoseMmolL\":200", ",\"glucoseMmolL\":0", ",\"durationMin\":-10",
            ",\"meal\":\"123456789012345678901234567890123456789012345678901\""})
    void createRefusesImpossibleValues(String extra) throws Exception {
        mockMvc.perform(post("/api/notes").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content(create(extra)))
                .andExpect(status().isBadRequest());
        verify(notesService, never()).createNote(any(), any());
    }

    @ParameterizedTest(name = "update refuses {0}")
    @ValueSource(strings = {
            "{\"insulinUnits\":500}", "{\"carbsGrams\":-1}", "{\"glucoseMmolL\":200}",
            "{\"comment\":\"" + "x" + "\"}"})
    void updateRefusesImpossibleValues(String body) throws Exception {
        if (body.contains("comment")) body = "{\"comment\":\"" + "x".repeat(1001) + "\"}";
        mockMvc.perform(put("/api/notes/" + noteId).principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        verify(notesService, never()).updateNote(any(), any(), any());
    }

    @Test
    @DisplayName("ordinary values and values at the bounds still save")
    void boundsAreInclusive() throws Exception {
        when(notesService.createNote(eq(userId), any())).thenReturn(new NoteDto());
        mockMvc.perform(post("/api/notes").principal(auth).contentType(MediaType.APPLICATION_JSON)
                        .content(create(",\"carbsGrams\":300,\"insulinUnits\":100,\"glucoseMmolL\":1.1")))
                .andExpect(status().is2xxSuccessful());
        mockMvc.perform(post("/api/notes").principal(auth).contentType(MediaType.APPLICATION_JSON)
                        .content(create(",\"carbsGrams\":0,\"insulinUnits\":0,\"glucoseMmolL\":33.3")))
                .andExpect(status().is2xxSuccessful());
    }
}
