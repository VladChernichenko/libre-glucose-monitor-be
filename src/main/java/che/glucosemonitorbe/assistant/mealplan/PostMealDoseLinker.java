package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.assistant.chat.ChatHistoryService;
import che.glucosemonitorbe.assistant.chat.ChatMessage;
import che.glucosemonitorbe.assistant.chat.ChatMessageRepository;
import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.domain.RapidInsulinLogged;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Ties a rapid dose logged outside a plan's own Took (quick log, Notes tab) to the meal it follows.
 * The dose joins the user's latest TOOK or EATEN plan when its time falls in that plan's window: up to
 * {@link #WINDOW} after the meal ({@code eatenAt}; for TOOK, after the planned eating time). A plan with
 * no dose yet takes it as its dose ({@code doseNoteId}, {@code doseUnits}, {@code doseAfterMeal}); a
 * plan that already has one records it in {@code topUps} (the user judged the first dose too small) and
 * keeps {@code totalDoseUnits}. A dose written by another plan's Took is never linked. Runs in the note
 * writer's transaction; deleting a linked dose unlinks it again.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostMealDoseLinker {

    /** How long after the meal a dose still counts as belonging to it. */
    public static final Duration WINDOW = Duration.ofMinutes(60);
    /** A dose logged this much before the meal's recorded time still follows it (tapping Eating lags). */
    static final Duration LEAD = Duration.ofMinutes(20);

    private final ChatMessageRepository repository;
    private final ChatHistoryService history;
    private final NoteRepository notes;
    private final UserSettingsService settings;

    @EventListener
    public void onRapidInsulin(RapidInsulinLogged e) {
        try {
            link(e);
        } catch (RuntimeException ex) {
            log.warn("Dose {} not linked to a meal plan: {}", e.noteId(), ex.toString());
        }
    }

    @EventListener
    public void onNoteDeleted(NoteDeleted e) {
        try {
            for (UUID id : repository.findMealPlanIdsMentioningNote(e.userId(), e.noteId().toString())) {
                ChatMessage m = repository.findForUpdate(id).filter(x -> e.userId().equals(x.getUserId())).orElse(null);
                if (m == null) continue;
                ObjectNode p = history.readPayload(m);
                if (unlink(p, e.noteId())) {
                    m.setPayload(p.toString());
                    history.save(m);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Dose {} not unlinked from its meal plan: {}", e.noteId(), ex.toString());
        }
    }

    private void link(RapidInsulinLogged e) {
        if (isPlanMessage(e.chatMessageId())) return; // another plan's own Took
        Note note = notes.findByIdAndUserId(e.noteId(), e.userId()).orElse(null);
        if (note == null || note.getTimestamp() == null || note.getInsulin() == null) return;
        LocalDateTime at = note.getTimestamp();
        for (UUID id : repository.findRecentDosableMealPlanIds(e.userId())) {
            ChatMessage m = repository.findForUpdate(id).filter(x -> e.userId().equals(x.getUserId())).orElse(null);
            if (m == null) continue;
            ObjectNode p = history.readPayload(m);
            if (!inWindow(p, at)) continue;
            attach(p, e.noteId(), note.getInsulin(), at, zone(e.userId()));
            m.setPayload(p.toString());
            history.save(m);
            return; // the newest plan in the window wins
        }
    }

    private boolean isPlanMessage(UUID chatMessageId) {
        if (chatMessageId == null) return false;
        return repository.findById(chatMessageId)
                .map(m -> MealActionService.INTENT_MEAL_PLAN.equals(m.getIntent())).orElse(false);
    }

    /** Whether a dose at {@code at} follows this TOOK or EATEN plan closely enough to belong to it. */
    static boolean inWindow(JsonNode p, LocalDateTime at) {
        String state = p.path("state").asText("");
        if (MealActionService.EATEN.equals(state) && p.hasNonNull("eatenAt")) {
            LocalDateTime ate = UserZones.parseWall(p.get("eatenAt").asText());
            return !at.isBefore(ate.minus(LEAD)) && !at.isAfter(ate.plus(WINDOW));
        }
        if (MealActionService.TOOK.equals(state) && p.hasNonNull("tookAt")) {
            LocalDateTime took = UserZones.parseWall(p.get("tookAt").asText());
            LocalDateTime eat = took.plusMinutes(p.path("pauseMinutes").asInt(0));
            return !at.isBefore(took) && !at.isAfter(eat.plus(WINDOW));
        }
        return false;
    }

    /**
     * First dose of a plan that has none becomes its dose; any later one is a top-up.
     *
     * @param zone the user's zone, on which the note's {@code at} is wall time
     */
    static void attach(ObjectNode p, UUID noteId, double units, LocalDateTime at, ZoneId zone) {
        if (!p.hasNonNull("doseNoteId")) {
            p.put("doseNoteId", noteId.toString());
            p.put("doseUnits", units);
            p.put("doseSource", MealActionService.DOSE_SOURCE_USER_ENTERED);
            p.put("doseAfterMeal", true);
            p.put("doseAt", MealActionService.iso(at, zone));
            return;
        }
        ArrayNode topUps = p.withArrayProperty("topUps");
        ObjectNode t = topUps.addObject();
        t.put("noteId", noteId.toString());
        t.put("units", units);
        t.put("at", MealActionService.iso(at, zone));
        refreshTotal(p);
    }

    /** Removes a deleted dose from the plan; true when the payload changed. */
    static boolean unlink(ObjectNode p, UUID noteId) {
        String id = noteId.toString();
        boolean changed = false;
        JsonNode topUps = p.path("topUps");
        if (topUps.isArray()) {
            ArrayNode kept = p.arrayNode();
            for (JsonNode t : topUps) {
                if (id.equals(t.path("noteId").asText())) changed = true; else kept.add(t);
            }
            if (changed) p.set("topUps", kept);
        }
        if (p.path("doseAfterMeal").asBoolean(false) && id.equals(p.path("doseNoteId").asText(null))) {
            changed = true;
            p.remove("doseNoteId");
            p.remove("doseUnits");
            p.remove("doseSource");
            p.remove("doseAfterMeal");
            p.remove("doseAt");
            JsonNode rest = p.path("topUps");
            if (rest.isArray() && !rest.isEmpty()) {
                ArrayNode next = (ArrayNode) rest;
                JsonNode first = next.remove(0);
                p.put("doseNoteId", first.path("noteId").asText());
                p.put("doseUnits", first.path("units").asDouble());
                p.put("doseSource", MealActionService.DOSE_SOURCE_USER_ENTERED);
                p.put("doseAfterMeal", true);
                p.put("doseAt", first.path("at").asText());
            }
        }
        if (changed) refreshTotal(p);
        return changed;
    }

    /** The user's saved zone, on which note times are wall time. */
    private ZoneId zone(UUID userId) {
        UserSettingsDTO s = settings.getUserSettings(userId);
        return s == null ? ZoneOffset.UTC : UserZones.resolve(s.getTimezone(), s.getUtcOffsetMinutes());
    }

    private static void refreshTotal(ObjectNode p) {
        JsonNode topUps = p.path("topUps");
        if (!topUps.isArray() || topUps.isEmpty()) {
            p.remove("topUps");
            p.remove("totalDoseUnits");
            return;
        }
        double total = p.path("doseUnits").asDouble(0.0);
        for (JsonNode t : topUps) total += t.path("units").asDouble(0.0);
        p.put("totalDoseUnits", total);
    }
}
