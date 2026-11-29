package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Frees a deleted note's photo, however the note was deleted (Notes tab, chat Undo, chat Remove). A meal
 * logged from a chat photo shares that photo's key with the chat message, so the chat thumbnail goes too:
 * the message's reference is cleared and the object removed from storage. A photo another of the user's
 * notes still shows is left alone. Failures are logged and swallowed: the delete itself has happened.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotePhotoCleanupListener {

    private final NoteRepository notes;
    private final ChatMessageRepository messages;
    private final NotePhotoStorageService storage;

    @EventListener
    public void onNoteDeleted(NoteDeleted e) {
        String key = e.photoKey();
        if (key == null || key.isBlank()) return;
        try {
            if (notes.existsByUserIdAndPhotoKey(e.userId(), key)) return;
            messages.clearPhotoKey(e.userId(), key);
            storage.delete(key);
        } catch (RuntimeException ex) {
            log.warn("Photo {} of deleted note {} not cleaned up: {}", key, e.noteId(), ex.toString());
        }
    }
}
