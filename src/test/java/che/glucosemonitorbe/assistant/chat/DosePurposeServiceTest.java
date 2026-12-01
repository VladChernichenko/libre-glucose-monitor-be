package che.glucosemonitorbe.assistant.chat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.assistant.quicklog.QuickLogParser;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DosePurposeServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 12, 0);

    private final CgmFreshnessService freshness = mock(CgmFreshnessService.class);
    private final ChatMessageRepository repository = mock(ChatMessageRepository.class);
    private final ChatHistoryService history = new ChatHistoryService(repository, new ObjectMapper());
    private final NoteRepository notes = mock(NoteRepository.class);
    private final UserSettingsService settings = mock(UserSettingsService.class);
    private final DosePurposeService service = new DosePurposeService(freshness, settings, history, notes);
    private final UUID user = UUID.randomUUID();

    private String ask(String text, Double mmol) {
        return ask(text, mmol, null, List.of());
    }

    private String ask(String text, Double mmol, Double forecastMin, List<UUID> noteIds) {
        when(freshness.freshReading(eq(user), any())).thenReturn(
                Optional.ofNullable(mmol).map(v -> new CgmReadingDTO(v, NOW, null, null)));
        return service.followUp(user, text, new QuickLogParser().parse(text, NOW).orElseThrow(), NOW,
                noteIds, forecastMin);
    }

    @Test
    void unitsOnlyAsksByGlucose() {
        assertEquals(DosePurposeService.ASK_PURPOSE, ask("3u", 7.1));
        assertEquals(DosePurposeService.ASK_MEAL, ask("3u", 7.0));
        assertEquals(DosePurposeService.ASK_MEAL, ask("3 ед", 5.2));
        assertEquals(DosePurposeService.ASK_PURPOSE, ask("3u", null));
    }

    @Test
    void aHighReadingIsACorrectionUnlessTheForecastGoesBelowTarget() {
        double target = che.glucosemonitorbe.dto.UserSettingsDTO.DEFAULT_TARGET_GLUCOSE_MMOL;
        Note note = new Note();
        UUID noteId = UUID.randomUUID();
        when(notes.findByIdAndUserId(noteId, user)).thenReturn(Optional.of(note));

        assertEquals(DosePurposeService.ASK_PURPOSE, ask("3u", 9.0, target - 0.1, List.of(noteId)));
        verifyNoInteractions(notes);
        assertEquals(DosePurposeService.CORRECTION, ask("3u", 9.0, target, List.of(noteId)));
        assertEquals("Correction", note.getMeal());
        verify(notes).save(note);
    }

    @Test
    void nothingToAskWhenTheMessageAlreadySays() {
        assertNull(ask("3u 40g", 9.0));
        assertNull(ask("18u T", 9.0));
        assertNull(ask("3u correction", 9.0));
        assertNull(ask("3 ед коррекция", 9.0));
        assertNull(ask("3u bolus", 5.0));
        assertNull(ask("3u 40 min ago", 9.0));
    }

    private ChatMessage message(ChatMessage.Role role, String payload) {
        ChatMessage m = new ChatMessage();
        m.setId(UUID.randomUUID());
        m.setUserId(user);
        m.setRole(role);
        m.setPayload(payload);
        when(repository.findById(m.getId())).thenReturn(Optional.of(m));
        return m;
    }

    @Test
    void answerRelabelsTheNoteAndIsRemembered() {
        Note note = new Note();
        UUID noteId = UUID.randomUUID();
        when(notes.findByIdAndUserId(noteId, user)).thenReturn(Optional.of(note));
        ChatMessage sent = message(ChatMessage.Role.USER, null);
        sent.setNoteIds(history.writeNoteIds(List.of(noteId)));
        ChatMessage reply = message(ChatMessage.Role.ASSISTANT,
                "{\"followUp\":\"ASK_PURPOSE\",\"userMessageId\":\"" + sent.getId() + "\"}");

        service.answer(user, reply.getId(), DosePurposeService.Purpose.CORRECTION);

        assertEquals("Correction", note.getMeal());
        verify(notes).save(note);
        assertTrue(reply.getPayload().contains("\"purpose\":\"CORRECTION\""));
    }

    @Test
    void answerIsRefusedAfterUndo() {
        ChatMessage sent = message(ChatMessage.Role.USER, "{\"undone\":true}");
        ChatMessage reply = message(ChatMessage.Role.ASSISTANT,
                "{\"followUp\":\"ASK_PURPOSE\",\"userMessageId\":\"" + sent.getId() + "\"}");

        assertThrows(ResponseStatusException.class,
                () -> service.answer(user, reply.getId(), DosePurposeService.Purpose.MEAL));
        verifyNoInteractions(notes);
    }
}
