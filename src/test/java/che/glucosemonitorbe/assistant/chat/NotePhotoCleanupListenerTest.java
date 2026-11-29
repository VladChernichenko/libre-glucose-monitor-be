package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NotePhotoCleanupListenerTest {

    private final NoteRepository notes = mock(NoteRepository.class);
    private final ChatMessageRepository messages = mock(ChatMessageRepository.class);
    private final NotePhotoStorageService storage = mock(NotePhotoStorageService.class);
    private final NotePhotoCleanupListener listener = new NotePhotoCleanupListener(notes, messages, storage);
    private final UUID user = UUID.randomUUID();
    private final String key = "notes/" + user + "/" + UUID.randomUUID() + "/meal.jpg";

    private NoteDeleted deleted(String photoKey) {
        return new NoteDeleted(user, UUID.randomUUID(), UUID.randomUUID(), "Deleted note", LocalDateTime.now(), photoKey);
    }

    @Test
    void deletedMealPhotoLeavesChatAndStorage() {
        when(notes.existsByUserIdAndPhotoKey(user, key)).thenReturn(false);

        listener.onNoteDeleted(deleted(key));

        InOrder order = inOrder(messages, storage);
        order.verify(messages).clearPhotoKey(user, key);
        order.verify(storage).delete(key);
    }

    @Test
    void photoAnotherNoteStillShowsIsKept() {
        when(notes.existsByUserIdAndPhotoKey(user, key)).thenReturn(true);

        listener.onNoteDeleted(deleted(key));

        verifyNoInteractions(messages, storage);
    }

    @Test
    void noteWithoutPhotoTouchesNothing() {
        listener.onNoteDeleted(deleted(null));
        listener.onNoteDeleted(deleted(" "));

        verifyNoInteractions(notes, messages, storage);
    }

    @Test
    void failureIsSwallowedSoTheDeleteStillSucceeds() {
        when(notes.existsByUserIdAndPhotoKey(user, key)).thenReturn(false);
        when(messages.clearPhotoKey(any(), any())).thenThrow(new IllegalStateException("db down"));

        listener.onNoteDeleted(deleted(key));

        verify(storage, never()).delete(any());
    }
}
