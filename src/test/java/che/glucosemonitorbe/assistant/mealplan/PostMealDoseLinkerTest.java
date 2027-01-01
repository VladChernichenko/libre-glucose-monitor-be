package che.glucosemonitorbe.assistant.mealplan;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import che.glucosemonitorbe.assistant.chat.ChatHistoryService;
import che.glucosemonitorbe.assistant.chat.ChatMessage;
import che.glucosemonitorbe.assistant.chat.ChatMessageRepository;
import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.domain.RapidInsulinLogged;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PostMealDoseLinkerTest {

    private static final LocalDateTime ATE = LocalDateTime.of(2026, 10, 31, 12, 0);

    private final ObjectMapper om = new ObjectMapper().findAndRegisterModules();
    private final ChatMessageRepository repository = mock(ChatMessageRepository.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private final UserSettingsService settings = mock(UserSettingsService.class);
    private final UUID user = UUID.randomUUID();
    private PostMealDoseLinker linker;

    @BeforeEach
    void setUp() {
        when(repository.save(any(ChatMessage.class))).thenAnswer(i -> i.getArgument(0));
        linker = new PostMealDoseLinker(repository, new ChatHistoryService(repository, om), notes, settings);
    }

    private ChatMessage plan(String state, String field, LocalDateTime at) {
        ChatMessage m = new ChatMessage();
        m.setId(UUID.randomUUID());
        m.setUserId(user);
        m.setRole(ChatMessage.Role.ASSISTANT);
        m.setIntent(MealActionService.INTENT_MEAL_PLAN);
        ObjectNode p = om.createObjectNode().put("state", state).put(field, MealActionService.iso(at));
        m.setPayload(p.toString());
        when(repository.findForUpdate(m.getId())).thenReturn(Optional.of(m));
        when(repository.findRecentDosableMealPlanIds(user)).thenReturn(List.of(m.getId()));
        return m;
    }

    private UUID dose(double units, LocalDateTime at, UUID chat) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setInsulin(units);
        n.setTimestamp(at);
        when(notes.findByIdAndUserId(n.getId(), user)).thenReturn(Optional.of(n));
        linker.onRapidInsulin(new RapidInsulinLogged(user, n.getId(), chat));
        return n.getId();
    }

    private JsonNode payload(ChatMessage m) throws Exception {
        return om.readTree(m.getPayload());
    }

    @Test
    void doseAfterMealWithoutDoseBecomesThePlansDose() throws Exception {
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);
        UUID note = dose(4.0, ATE.plusMinutes(5), null);

        JsonNode p = payload(m);
        assertEquals(note.toString(), p.get("doseNoteId").asText());
        assertEquals(4.0, p.get("doseUnits").asDouble());
        assertTrue(p.get("doseAfterMeal").asBoolean());
        assertEquals(MealActionService.DOSE_SOURCE_USER_ENTERED, p.get("doseSource").asText());
        assertFalse(p.has("topUps"));
    }

    @Test
    void secondDoseIsATopUpWithTotal() throws Exception {
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);
        dose(4.0, ATE.plusMinutes(5), null);
        UUID top = dose(1.5, ATE.plusMinutes(40), null);

        JsonNode p = payload(m);
        assertEquals(4.0, p.get("doseUnits").asDouble());
        assertEquals(1, p.get("topUps").size());
        assertEquals(top.toString(), p.get("topUps").get(0).get("noteId").asText());
        assertEquals(5.5, p.get("totalDoseUnits").asDouble());
    }

    @Test
    void doseOutsideWindowIsNotLinked() throws Exception {
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);
        dose(2.0, ATE.plusMinutes(61), null);
        dose(2.0, ATE.minusMinutes(21), null);
        assertFalse(payload(m).has("doseNoteId"));
    }

    @Test
    void doseWrittenByAnotherPlansTookIsNotLinked() throws Exception {
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);
        ChatMessage other = new ChatMessage();
        other.setId(UUID.randomUUID());
        other.setIntent(MealActionService.INTENT_MEAL_PLAN);
        when(repository.findById(other.getId())).thenReturn(Optional.of(other));
        dose(3.0, ATE.plusMinutes(5), other.getId());
        assertFalse(payload(m).has("doseNoteId"));
    }

    @Test
    void tookPlanTakesTopUpBeforeAndAfterEating() throws Exception {
        ChatMessage m = plan(MealActionService.TOOK, "tookAt", ATE);
        ObjectNode p = (ObjectNode) payload(m);
        p.put("pauseMinutes", 15).put("doseNoteId", UUID.randomUUID().toString()).put("doseUnits", 3.0);
        m.setPayload(p.toString());
        dose(1.0, ATE.plusMinutes(70), null);
        assertEquals(4.0, payload(m).get("totalDoseUnits").asDouble());
    }

    @Test
    void deletingTheLinkedDoseUnlinksAndPromotesTopUp() throws Exception {
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);
        UUID first = dose(4.0, ATE.plusMinutes(5), null);
        UUID top = dose(1.5, ATE.plusMinutes(40), null);
        when(repository.findMealPlanIdsMentioningNote(user, first.toString())).thenReturn(List.of(m.getId()));

        linker.onNoteDeleted(new NoteDeleted(user, first, null));

        JsonNode p = payload(m);
        assertEquals(top.toString(), p.get("doseNoteId").asText());
        assertEquals(1.5, p.get("doseUnits").asDouble());
        assertFalse(p.has("topUps"));
        assertFalse(p.has("totalDoseUnits"));
    }

    @Test
    void windowReadsStoredTimesWithAndWithoutOffset() {
        for (String ate : new String[] {"2026-10-31T12:00:00", "2026-10-31T12:00:00+03:00", "2026-10-31T12:00:00Z"}) {
            ObjectNode eaten = om.createObjectNode().put("state", MealActionService.EATEN).put("eatenAt", ate);
            assertTrue(PostMealDoseLinker.inWindow(eaten, ATE.plusMinutes(60)), ate);
            assertFalse(PostMealDoseLinker.inWindow(eaten, ATE.plusMinutes(61)), ate);

            ObjectNode took = om.createObjectNode().put("state", MealActionService.TOOK).put("tookAt", ate)
                    .put("pauseMinutes", 15);
            assertTrue(PostMealDoseLinker.inWindow(took, ATE.plusMinutes(75)), ate);
            assertFalse(PostMealDoseLinker.inWindow(took, ATE.minusMinutes(1)), ate);
        }
    }

    @Test
    void linkedDoseTimesCarryTheUsersOffset() throws Exception {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setTimezone("Europe/Moscow");
        when(settings.getUserSettings(user)).thenReturn(s);
        ChatMessage m = plan(MealActionService.EATEN, "eatenAt", ATE);

        dose(4.0, ATE.plusMinutes(5), null);
        dose(1.5, ATE.plusMinutes(40), null);

        JsonNode p = payload(m);
        assertEquals("2026-10-31T12:05:00+03:00", p.get("doseAt").asText());
        assertEquals("2026-10-31T12:40:00+03:00", p.get("topUps").get(0).get("at").asText());
    }
}
