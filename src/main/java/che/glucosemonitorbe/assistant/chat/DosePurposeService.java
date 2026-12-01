package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.assistant.quicklog.QuickLogCommand;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.exception.ResourceNotFoundException;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * What to ask after rapid insulin was logged without carbs. The dose is always saved first (it counts as
 * insulin on board at once); the answer only relabels the note.
 */
@Service
@RequiredArgsConstructor
public class DosePurposeService {

    /** High, but the forecast goes below target: a pre-bolus or a correction? */
    public static final String ASK_PURPOSE = "ASK_PURPOSE";
    /** Otherwise the insulin is for food: ask for a photo or a description of the meal. */
    public static final String ASK_MEAL = "ASK_MEAL";
    /** High and the forecast stays at or above target: saved as a correction, nothing to ask. */
    public static final String CORRECTION = "CORRECTION";

    static final double HIGH_GLUCOSE_MMOL = 7.0;
    /** An older (backdated) dose is not asked about: the current glucose says nothing about it. */
    static final Duration RECENT = Duration.ofMinutes(15);
    private static final Pattern NAMES_PURPOSE = Pattern.compile(
            "(?iu)(?<!\\p{L})(correction|коррекция|bolus|prebolus)(?!\\p{L})");

    private final CgmFreshnessService freshness;
    private final UserSettingsService settings;
    private final ChatHistoryService history;
    private final NoteRepository notes;

    public enum Purpose { MEAL, CORRECTION }

    public record Result(UUID messageId, Purpose purpose) {}

    /**
     * Null when there is nothing to say. At or below {@link #HIGH_GLUCOSE_MMOL} the meal is asked for.
     * Above it, a dose whose forecast stays at or above target is a correction and the note is labelled so;
     * one that goes below target makes sense only if food is coming, so the purpose is asked. Without a
     * fresh reading or a forecast the purpose is asked, not assumed.
     *
     * @param forecastMin the lowest forecast value including this dose; null when unavailable
     */
    public String followUp(UUID userId, String text, QuickLogCommand cmd, LocalDateTime clientNow,
                           List<UUID> noteIds, Double forecastMin) {
        if (cmd.kind() != QuickLogCommand.Kind.RAPID || NAMES_PURPOSE.matcher(text).find()
                || cmd.at().isBefore(clientNow.minus(RECENT))) {
            return null;
        }
        Optional<CgmReadingDTO> reading = freshness.freshReading(userId, Instant.now());
        if (reading.isEmpty()) return ASK_PURPOSE;
        if (reading.get().mmol() <= HIGH_GLUCOSE_MMOL) return ASK_MEAL;
        if (forecastMin == null || forecastMin < target(userId)) return ASK_PURPOSE;
        label(userId, noteIds, Purpose.CORRECTION);
        return CORRECTION;
    }

    private void label(UUID userId, List<UUID> noteIds, Purpose purpose) {
        for (UUID noteId : noteIds) {
            Note note = notes.findByIdAndUserId(noteId, userId).orElseThrow(DosePurposeService::conflict);
            note.setMeal(purpose == Purpose.MEAL ? "Pre-bolus" : "Correction");
            notes.save(note);
        }
    }

    private double target(UUID userId) {
        UserSettingsDTO s = settings.getUserSettings(userId);
        return s != null && s.getTargetGlucoseMmol() != null ? s.getTargetGlucoseMmol()
                : UserSettingsDTO.DEFAULT_TARGET_GLUCOSE_MMOL;
    }

    /** {@code messageId} is the user message or the reply to it; owner only. A repeat answer overwrites. */
    public Result answer(UUID userId, UUID messageId, Purpose purpose) {
        ChatMessage message = owned(userId, messageId);
        ChatMessage reply = null;
        if (message.getRole() == ChatMessage.Role.ASSISTANT) {
            reply = message;
            String userMessageId = history.readPayload(reply).path("userMessageId").asText(null);
            if (userMessageId == null) throw conflict();
            message = owned(userId, UUID.fromString(userMessageId));
        }
        if (reply == null || history.readPayload(message).path("undone").asBoolean(false)) throw conflict();
        ObjectNode payload = history.readPayload(reply);
        if (!ASK_PURPOSE.equals(payload.path("followUp").asText(null))) throw conflict();
        label(userId, history.readNoteIds(message), purpose);
        payload.put("purpose", purpose.name());
        reply.setPayload(payload.toString());
        history.save(reply);
        return new Result(reply.getId(), purpose);
    }

    private ChatMessage owned(UUID userId, UUID id) {
        return history.find(id)
                .filter(m -> userId.equals(m.getUserId()))
                .orElseThrow(() -> new ResourceNotFoundException("Chat message not found: " + id));
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "This dose has no open question");
    }
}
