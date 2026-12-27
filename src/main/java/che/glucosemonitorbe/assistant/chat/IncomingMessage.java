package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.storage.NotePhotoStorageService;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * A validated chat message from the client. {@code clientNow} is the user's local wall time: the
 * server clock in the user's zone, after the client's clock was checked against it (used as
 * "now" by the quick-log parser and for note timestamps); {@code photoKey} is the storage key of an
 * already-uploaded photo, or null.
 */
public record IncomingMessage(String text, String photoKey, LocalDateTime clientNow, ZoneId zone,
                              byte[] photoBytes, String photoContentType,
                              NotePhotoStorageService.PhotoObject secondPhoto, boolean diary) {

    /** A message from the full app, not the diary-only build. */
    public IncomingMessage(String text, String photoKey, LocalDateTime clientNow, ZoneId zone,
                           byte[] photoBytes, String photoContentType,
                           NotePhotoStorageService.PhotoObject secondPhoto) {
        this(text, photoKey, clientNow, zone, photoBytes, photoContentType, secondPhoto, false);
    }

    public IncomingMessage(String text, String photoKey, LocalDateTime clientNow, ZoneId zone,
                           byte[] photoBytes, String photoContentType) {
        this(text, photoKey, clientNow, zone, photoBytes, photoContentType, null);
    }

    /** A message whose photo, if any, is already in object storage. */
    public IncomingMessage(String text, String photoKey, LocalDateTime clientNow, ZoneId zone) {
        this(text, photoKey, clientNow, zone, null, null, null);
    }

    public boolean hasText() {
        return text != null && !text.isBlank();
    }

    public boolean hasPhoto() {
        return photoKey != null || (photoBytes != null && photoBytes.length > 0);
    }
}
