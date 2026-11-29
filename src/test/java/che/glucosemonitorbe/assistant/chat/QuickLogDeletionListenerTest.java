package che.glucosemonitorbe.assistant.chat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class QuickLogDeletionListenerTest {

    private final UUID user = UUID.randomUUID();
    private final ChatMessageRepository messages = mock(ChatMessageRepository.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private QuickLogDeletionListener listener;

    @BeforeEach
    void setUp() {
        when(messages.save(any())).thenAnswer(i -> i.getArgument(0));
        listener = new QuickLogDeletionListener(
                new ChatHistoryService(messages, JsonMapper.builder().findAndAddModules().build()), notes);
    }

    private ChatMessage quickLog(UUID... noteIds) {
        ChatMessage m = new ChatMessage();
        m.setId(UUID.randomUUID());
        m.setUserId(user);
        m.setRole(ChatMessage.Role.USER);
        StringBuilder ids = new StringBuilder("[");
        for (int i = 0; i < noteIds.length; i++) ids.append(i == 0 ? "" : ",").append('"').append(noteIds[i]).append('"');
        m.setNoteIds(ids.append(']').toString());
        when(messages.findById(m.getId())).thenReturn(Optional.of(m));
        return m;
    }

    @Test
    void deletingTheLastNoteOfAQuickLogMarksItUndone() {
        UUID noteId = UUID.randomUUID();
        ChatMessage log = quickLog(noteId);

        listener.onNoteDeleted(new NoteDeleted(user, noteId, log.getId()));

        assertTrue(log.getPayload().contains("\"undone\":true"), log.getPayload());
    }

    @Test
    void aQuickLogWithANoteLeftStaysUndoable() {
        UUID deleted = UUID.randomUUID();
        UUID left = UUID.randomUUID();
        ChatMessage log = quickLog(deleted, left);
        when(notes.findByIdAndUserId(left, user)).thenReturn(Optional.of(mock(Note.class)));

        listener.onNoteDeleted(new NoteDeleted(user, deleted, log.getId()));

        assertNull(log.getPayload());
        verify(messages, never()).save(any());
    }

    @Test
    void anotherUsersMessageIsNotTouched() {
        UUID noteId = UUID.randomUUID();
        ChatMessage log = quickLog(noteId);

        listener.onNoteDeleted(new NoteDeleted(UUID.randomUUID(), noteId, log.getId()));

        verify(messages, never()).save(any());
    }

    private ChatMessage mealPlan(UUID... noteIds) {
        ChatMessage m = quickLog(noteIds);
        m.setRole(ChatMessage.Role.ASSISTANT);
        m.setIntent("meal_plan");
        m.setPayload("{\"state\":\"EATEN\"}");
        return m;
    }

    @Test
    void deletingEveryNoteOfAMealPlanMarksItNotesDeleted() {
        // The app strikes the plan's text through once its dose and meal are gone (dashboard Del or chat Remove).
        UUID dose = UUID.randomUUID();
        UUID meal = UUID.randomUUID();
        ChatMessage plan = mealPlan(dose, meal);

        listener.onNoteDeleted(new NoteDeleted(user, meal, plan.getId()));

        assertTrue(plan.getPayload().contains("\"notesDeleted\":true"), plan.getPayload());
        assertTrue(plan.getPayload().contains("\"state\":\"EATEN\""), plan.getPayload());
        assertFalse(plan.getPayload().contains("undone"), plan.getPayload());
    }

    @Test
    void deletingTheMealNoteWithTheDoseLeftMarksThePlanMealDeleted() {
        // The card stops showing the meal as eaten; the dose stays logged and notesDeleted stays unset.
        UUID dose = UUID.randomUUID();
        UUID meal = UUID.randomUUID();
        ChatMessage plan = mealPlan(dose, meal);
        plan.setPayload("{\"state\":\"EATEN\",\"mealNoteId\":\"" + meal + "\",\"doseNoteId\":\"" + dose + "\"}");
        when(notes.findByIdAndUserId(dose, user)).thenReturn(Optional.of(mock(Note.class)));

        listener.onNoteDeleted(new NoteDeleted(user, meal, plan.getId()));

        assertTrue(plan.getPayload().contains("\"mealDeleted\":true"), plan.getPayload());
        assertFalse(plan.getPayload().contains("notesDeleted"), plan.getPayload());
    }

    @Test
    void deletingTheDoseNoteWithTheMealLeftIsNotMarked() {
        UUID dose = UUID.randomUUID();
        UUID meal = UUID.randomUUID();
        ChatMessage plan = mealPlan(dose, meal);
        plan.setPayload("{\"state\":\"EATEN\",\"mealNoteId\":\"" + meal + "\",\"doseNoteId\":\"" + dose + "\"}");
        when(notes.findByIdAndUserId(meal, user)).thenReturn(Optional.of(mock(Note.class)));

        listener.onNoteDeleted(new NoteDeleted(user, dose, plan.getId()));

        verify(messages, never()).save(any());
    }
}
