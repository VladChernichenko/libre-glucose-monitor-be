package che.glucosemonitorbe.assistant.chat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import che.glucosemonitorbe.assistant.quicklog.QuickLogParser;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DosePurposeServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 12, 0);

    private final ChatMessageRepository repository = mock(ChatMessageRepository.class);
    private final ChatHistoryService history = new ChatHistoryService(repository, new ObjectMapper());
    private final NoteRepository notes = mock(NoteRepository.class);
    private final DosePurposeService service = new DosePurposeService(history, notes);
    private final UUID user = UUID.randomUUID();

    private String ask(String text, List<UUID> noteIds) {
        return service.followUp(user, text, new QuickLogParser().parse(text, NOW).orElseThrow(), NOW,
                noteIds);
    }

    @Test
    void aRecentDoseIsAlwaysAskedAboutAndNeverLabelledFromTheForecast() {
        Note note = new Note();
        UUID noteId = UUID.randomUUID();

        assertEquals(DosePurposeService.ASK_PURPOSE, ask("3u", List.of(noteId)));
        assertEquals(DosePurposeService.ASK_PURPOSE, ask("3 ед", List.of(noteId)));
        verifyNoInteractions(notes);
        assertNull(note.getMeal());
    }

    @Test
    void nothingToSayWhenTheMessageAlreadySays() {
        for (String text : List.of("3u 40g", "18u T", "3u correction", "3 ед коррекция", "3u bolus",
                "3u 40 min ago")) {
            assertNull(ask(text, List.of()), text);
        }
        verifyNoInteractions(notes);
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
