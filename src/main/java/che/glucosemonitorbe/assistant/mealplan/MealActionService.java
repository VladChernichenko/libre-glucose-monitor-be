package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.assistant.chat.ChatHistoryService;
import che.glucosemonitorbe.assistant.chat.ChatMessage;
import che.glucosemonitorbe.assistant.chat.ChatMessageRepository;
import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.assistant.quicklog.AssistantNoteWriter;
import che.glucosemonitorbe.assistant.quicklog.QuickLogCommand;
import che.glucosemonitorbe.assistant.quicklog.QuickLogRejectedException;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotTrigger;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.CreateNoteRequest;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.exception.DosingRefusalReason;
import che.glucosemonitorbe.exception.ResourceNotFoundException;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.NotesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.observer.HypoThresholds;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The meal card's actions, as a state machine on the assistant plan message's payload:
 * {@code PLANNED -> TOOK -> EATEN | SKIPPED}, {@code PLANNED -> EATEN} (meal without insulin),
 * {@code PLANNED -> SKIPPED}, and {@code PLANNED -> SUPERSEDED} when a newer plan is made or other
 * rapid insulin is logged ({@link #supersedeForRapidInsulin}). Took saves
 * only the dose note; Eating saves the meal note at the tap moment or a validated earlier {@code ateAt}. No action ever writes a note dated
 * after {@code now}, so a skipped or late meal never leaves a phantom meal in COB. Event proposals:
 * {@code PROPOSED -> CONFIRMED}. Each action row-locks the message, so a double tap acts once
 * (the second gets 409). The low re-check of a chosen dose ({@link #recheck}) is read-only.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MealActionService {

    public static final String INTENT_MEAL_PLAN = "meal_plan";
    public static final String INTENT_EVENT_PROPOSAL = "event_proposal";

    public static final String PLANNED = "PLANNED";
    public static final String TOOK = "TOOK";
    public static final String EATEN = "EATEN";
    public static final String SKIPPED = "SKIPPED";
    public static final String PROPOSED = "PROPOSED";
    public static final String CONFIRMED = "CONFIRMED";
    /** A PLANNED plan replaced by a newer plan, or priced before other rapid insulin; no action is allowed on it. */
    public static final String SUPERSEDED = "SUPERSEDED";

    public static final String DOSE_SOURCE_PLAN = "PLAN";
    public static final String DOSE_SOURCE_USER_ENTERED = "USER_ENTERED";

    /** A plan's dose may be prefilled on the card only until plannedAt + this. */
    public static final Duration DOSE_VALIDITY = Duration.ofMinutes(15);
    /** The card turns amber when the meal is not logged within pause + this. */
    static final Duration OVERDUE_GRACE = Duration.ofMinutes(45);
    static final int MAX_PAUSE_MINUTES = 60;
    static final int MAX_EARLIER_MEAL_HOURS = 24;
    static final double MAX_CARBS_G = 300.0;
    static final double MAX_FAT_PROTEIN_G = 300.0;
    static final double MAX_FIBER_G = 100.0;
    static final double MIN_PORTION_G = 1.0;
    static final double MAX_PORTION_G = 2000.0;

    private final ChatMessageRepository repository;
    private final ChatHistoryService history;
    private final AssistantNoteWriter noteWriter;
    private final NotesService notesService;
    private final ObjectMapper objectMapper;
    private final PreBolusPauseOptimizer optimizer;
    private final CgmFreshnessService freshness;
    private final UserSettingsService settings;
    private final InsulinCalculatorService calculator;
    private final ForecastSnapshotTrigger snapshots;
    private final NoteRepository noteRepository;
    private final NotePhotoStorageService photoStorage;

    /** Outcome of a card action: the new state, the note it saved, and the message's full payload. */
    public record ActionResult(UUID messageId, String state, UUID noteId, JsonNode payload) {}

    /**
     * Took it: saves the dose note at {@code now} and starts the pause; the planned meal stays on the message.
     *
     * @param zone the zone {@code now} is wall time on; the payload's times carry its offset
     */
    @Transactional
    public ActionResult took(UUID userId, UUID messageId, double doseUnits, int pauseMinutes, LocalDateTime now,
                             ZoneId zone) {
        if (!Double.isFinite(doseUnits) || doseUnits <= 0) {
            throw badRequest("doseUnits must be greater than 0");
        }
        if (pauseMinutes < 0 || pauseMinutes > MAX_PAUSE_MINUTES) {
            throw badRequest("pauseMinutes must be between 0 and " + MAX_PAUSE_MINUTES);
        }
        ChatMessage m = locked(userId, messageId, INTENT_MEAL_PLAN);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(PLANNED));

        UUID noteId;
        try {
            noteId = noteWriter.write(userId, new QuickLogCommand(QuickLogCommand.Kind.RAPID, doseUnits, null, now),
                    m.getId()).noteIds().get(0);
        } catch (QuickLogRejectedException e) {
            throw badRequest(e.getMessage()); // e.g. above the user's max bolus
        }
        JsonNode advised = p.path("plan").path("doseUnits");
        p.put("state", TOOK);
        p.put("tookAt", iso(now, zone));
        p.put("doseUnits", doseUnits);
        if (advised.isNumber()) p.put("advisedDoseUnits", advised.asDouble());
        else p.putNull("advisedDoseUnits");
        p.put("doseSource", advisedDoseTaken(p, doseUnits, now) ? DOSE_SOURCE_PLAN : DOSE_SOURCE_USER_ENTERED);
        p.put("pauseMinutes", pauseMinutes);
        p.put("eatAt", iso(now.plusMinutes(pauseMinutes), zone));
        p.put("overdueAt", iso(now.plusMinutes(pauseMinutes).plus(OVERDUE_GRACE), zone));
        p.put("doseNoteId", noteId.toString());
        return save(m, p, noteId);
    }

    /**
     * While the pause after Took runs, the user may still decide how much to eat: the planned meal is
     * rescaled to {@code grams}. Nothing is logged and the injected dose stays as it was.
     * {@code dosedGrams} keeps the weight the dose was taken for.
     */
    @Transactional
    public ActionResult portion(UUID userId, UUID messageId, double grams) {
        if (!Double.isFinite(grams) || grams < MIN_PORTION_G || grams > MAX_PORTION_G) {
            throw badRequest("grams must be between " + (int) MIN_PORTION_G + " and " + (int) MAX_PORTION_G);
        }
        ChatMessage m = locked(userId, messageId, INTENT_MEAL_PLAN);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(TOOK));
        double current = MealPortion.totalGrams(p)
                .orElseThrow(() -> badRequest("This plan has no weight to change"));
        if (!p.hasNonNull("dosedGrams")) p.put("dosedGrams", current);
        MealPortion.scale(p, grams / current);
        JsonNode meal = p.path("meal");
        validate(new MealMacros(meal.path("carbs").asDouble(0.0), meal.path("fat").asDouble(0.0),
                meal.path("protein").asDouble(0.0), meal.path("fiber").asDouble(0.0), nullable(meal, "gi")));
        return save(m, p, null);
    }

    /** Eating now with the planned macros. */
    @Transactional
    public ActionResult eating(UUID userId, UUID messageId, MealMacros macros, LocalDateTime now, ZoneId zone) {
        return macros == null
                ? eating(userId, messageId, null, null, null, null, null, null, now, zone)
                : eating(userId, messageId, macros.carbs(), macros.fat(), macros.protein(), macros.fiber(),
                        macros.gi(), null, now, zone);
    }

    /**
     * Eating: saves the meal note at {@code ateAt} (default {@code now}). Each null macro is taken from
     * the planned meal, so the card may send only what the user edited. From TOOK (after the dose) or
     * straight from PLANNED (meal without insulin: no dose note, no doseSource). {@code ateAt} is never
     * in the future; after a dose (TOOK) not before tookAt, and from PLANNED up to a day back, so a meal
     * that could not be entered at the time can be photographed later.
     *
     * @param zone the zone {@code ateAt} and {@code now} are wall time on; {@code eatenAt} carries its offset
     */
    @Transactional
    public ActionResult eating(UUID userId, UUID messageId, Double carbs, Double fat, Double protein, Double fiber,
                               Double gi, LocalDateTime ateAt, LocalDateTime now, ZoneId zone) {
        ChatMessage m = locked(userId, messageId, INTENT_MEAL_PLAN);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(PLANNED, TOOK));
        boolean preBolused = TOOK.equals(p.path("state").asText());
        LocalDateTime ate = ateAt != null ? ateAt : now;
        LocalDateTime tookAt = preBolused && p.hasNonNull("tookAt")
                ? UserZones.parseWall(p.get("tookAt").asText()) : null;
        if (ate.isAfter(now)) {
            throw badRequest("ateAt " + iso(ate) + " is in the future (now is " + iso(now) + ")");
        }
        if (tookAt != null && ate.isBefore(tookAt)) {
            throw badRequest("ateAt " + iso(ate) + " is before tookAt " + iso(tookAt));
        }
        if (!preBolused && ate.isBefore(now.minusHours(MAX_EARLIER_MEAL_HOURS))) {
            throw badRequest("ateAt " + iso(ate) + " is more than " + MAX_EARLIER_MEAL_HOURS + " hours ago");
        }
        JsonNode planned = p.path("meal");
        MealMacros meal = new MealMacros(
                pick(carbs, planned, "carbs"), pick(fat, planned, "fat"), pick(protein, planned, "protein"),
                pick(fiber, planned, "fiber"), gi != null ? gi : nullable(planned, "gi"), plannedFoods(planned));
        validate(meal);

        List<String> foods = foodNames(p);
        CreateNoteRequest req = new CreateNoteRequest();
        req.setTimestamp(ate);
        req.setCarbs(meal.carbs());
        // The photo's carb range belongs to the planned value: an edited number is the user's own.
        JsonNode range = p.path("plan").path("carbs");
        if (range.has("low") && range.has("high") && Math.abs(meal.carbs() - range.path("mid").asDouble()) < 0.05) {
            req.setCarbsLow(range.get("low").asDouble());
            req.setCarbsHigh(range.get("high").asDouble());
        }
        req.setInsulin(0.0);
        // Notes list title: "buckwheat, grape, milk" from plan items (not the generic "Meal").
        req.setMeal(mealTitle(foods));
        req.setType(Note.TYPE_NORMAL);
        req.setComment(truncate(p.path("description").asText(null), 500));
        req.setChatMessageId(m.getId());
        // Same shape as the plan's prospective meal, so the logged meal forecasts like the planned one.
        req.setNutritionProfile(json(NutritionSnapshot.builder()
                .totalCarbs(meal.carbs()).fat(meal.fat()).protein(meal.protein()).fiber(meal.fiber())
                .estimatedGi(meal.gi())
                .normalizedFoods(foods.isEmpty() ? null : foods)
                .foodMassBreakdown(meal.foods())
                .build()));
        UUID noteId = notesService.createNote(userId, req).getId();
        String photoKey = mealPhotoKey(userId, p);
        if (photoKey != null) {
            // The chat photo of this meal is already in storage: show it on the meal note too.
            notesService.attachStoredPhoto(userId, noteId, photoKey);
        }

        p.put("state", EATEN);
        p.put("eatenAt", iso(ate, zone));
        p.put("mealNoteId", noteId.toString());
        p.set("eatenMeal", objectMapper.valueToTree(meal));
        if (preBolused && p.hasNonNull("doseNoteId")) {
            // The dose note froze a dose-only forecast; with the meal eaten it would score as a miss.
            snapshots.noteExcluded(UUID.fromString(p.get("doseNoteId").asText()));
        }
        return save(m, p, noteId);
    }

    /** Storage key of the photo the user sent with the meal-prep message this plan answers, if any. */
    private String mealPhotoKey(UUID userId, ObjectNode p) {
        String userMessageId = p.path("userMessageId").asText(null);
        if (userMessageId == null) return null;
        try {
            return repository.findById(UUID.fromString(userMessageId))
                    .filter(u -> userId.equals(u.getUserId()))
                    .map(ChatMessage::getPhotoKey)
                    .filter(k -> !k.isBlank())
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Not eating: ends the plan. After Took the dose note stays (the insulin was injected). */
    @Transactional
    public ActionResult skip(UUID userId, UUID messageId, LocalDateTime now, ZoneId zone) {
        ChatMessage m = locked(userId, messageId, INTENT_MEAL_PLAN);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(PLANNED, TOOK));
        p.put("state", SKIPPED);
        p.put("skippedAt", iso(now, zone));
        ActionResult result = save(m, p, null);
        deleteUserMessagePhoto(userId, p);
        return result;
    }

    /**
     * Deletes the photo from the user message that prompted this plan, if no other note still
     * references the same storage key. Failures are swallowed: the skip itself has already happened.
     */
    private void deleteUserMessagePhoto(UUID userId, ObjectNode payload) {
        deletePhotoOfMessage(userId, payload.path("userMessageId").asText(null));
    }

    /** Moves the photo of the plan's own message to {@code heirId} when that message has none; false if not moved. */
    private boolean handPhotoOver(UUID userId, ObjectNode payload, UUID heirId) {
        String from = payload.path("userMessageId").asText(null);
        if (heirId == null || from == null) return false;
        try {
            ChatMessage old = repository.findById(UUID.fromString(from))
                    .filter(u -> userId.equals(u.getUserId())).orElse(null);
            ChatMessage heir = repository.findById(heirId)
                    .filter(u -> userId.equals(u.getUserId())).orElse(null);
            if (old == null || heir == null || old.getId().equals(heir.getId())) return false;
            String key = old.getPhotoKey();
            if (key == null || key.isBlank() || (heir.getPhotoKey() != null && !heir.getPhotoKey().isBlank())) {
                return false;
            }
            heir.setPhotoKey(key);
            old.setPhotoKey(null);
            repository.save(heir);
            repository.save(old);
            return true;
        } catch (RuntimeException e) {
            log.warn("Photo hand-over failed for user {} message {}: {}", userId, from, e.toString());
            return false;
        }
    }

    /**
     * Same cleanup for a message id: the photo is gone from storage and the chat row. Used when a plan is
     * skipped or replaced, and when the meal in the photo could not be recognised.
     */
    public void deletePhotoOfMessage(UUID userId, String userMessageId) {
        if (userMessageId == null) return;
        try {
            UUID umId = UUID.fromString(userMessageId);
            ChatMessage userMsg = repository.findById(umId)
                    .filter(u -> userId.equals(u.getUserId()))
                    .orElse(null);
            if (userMsg == null) return;
            String key = userMsg.getPhotoKey();
            if (key == null || key.isBlank()) return;
            if (noteRepository.existsByUserIdAndPhotoKey(userId, key)) return;
            userMsg.setPhotoKey(null);
            repository.save(userMsg);
            photoStorage.delete(key);
        } catch (RuntimeException e) {
            log.warn("Photo cleanup failed for user {} message {}: {}", userId, userMessageId, e.toString());
        }
    }

    /**
     * A new plan replaces the user's other PLANNED plans: each is row-locked and, if still PLANNED,
     * marked SUPERSEDED (a plan that was meanwhile TOOK is left alone). Returns the superseded ids.
     */
    @Transactional
    public List<UUID> supersedeOlderPlans(UUID userId, UUID newPlanId, LocalDateTime now, ZoneId zone) {
        return supersedeOlderPlans(userId, newPlanId, now, null, zone);
    }

    /**
     * As above. When {@code photoHeirMessageId} (the message that asked for the new plan) has no photo of
     * its own, the replaced plan's photo moves to it: an edited plan keeps the picture of the meal.
     */
    @Transactional
    public List<UUID> supersedeOlderPlans(UUID userId, UUID newPlanId, LocalDateTime now, UUID photoHeirMessageId,
                                          ZoneId zone) {
        List<UUID> superseded = new ArrayList<>();
        for (UUID id : repository.findPlannedPlanIds(userId, newPlanId)) {
            ChatMessage m = repository.findForUpdate(id).filter(x -> userId.equals(x.getUserId())).orElse(null);
            if (m == null || !INTENT_MEAL_PLAN.equals(m.getIntent())) continue;
            ObjectNode p = history.readPayload(m);
            if (!PLANNED.equals(p.path("state").asText())) continue;
            p.put("state", SUPERSEDED);
            p.put("supersededBy", newPlanId.toString());
            p.put("supersededAt", iso(now, zone));
            save(m, p, null);
            if (!handPhotoOver(userId, p, photoHeirMessageId)) deleteUserMessagePhoto(userId, p);
            superseded.add(id);
        }
        return superseded;
    }

    /**
     * Stacking guard: a rapid dose was logged, so every PLANNED plan of the user (priced without it) is
     * row-locked and, if still PLANNED, marked SUPERSEDED; TOOK plans are never touched. The plan whose
     * own Took wrote the dose ({@code excludePlanId}, the note's chat message) is skipped: it turns TOOK
     * in that same transaction. Returns the superseded ids.
     */
    @Transactional
    public List<UUID> supersedeForRapidInsulin(UUID userId, UUID noteId, UUID excludePlanId, LocalDateTime now,
                                               ZoneId zone) {
        // "id <> NULL" matches nothing in SQL, so a dose without a chat message excludes the nil UUID.
        UUID exclude = excludePlanId != null ? excludePlanId : new UUID(0L, 0L);
        List<UUID> superseded = new ArrayList<>();
        for (UUID id : repository.findPlannedPlanIds(userId, exclude)) {
            ChatMessage m = repository.findForUpdate(id).filter(x -> userId.equals(x.getUserId())).orElse(null);
            if (m == null || !INTENT_MEAL_PLAN.equals(m.getIntent())) continue;
            ObjectNode p = history.readPayload(m);
            if (!PLANNED.equals(p.path("state").asText())) continue;
            p.put("state", SUPERSEDED);
            p.put("supersededByNoteId", noteId.toString());
            p.put("supersededAt", iso(now, zone));
            save(m, p, null);
            deleteUserMessagePhoto(userId, p);
            superseded.add(id);
        }
        return superseded;
    }

    /** Confirm a proposed event: saves a note at {@code now} with the proposal's context tags. */
    @Transactional
    public ActionResult confirmEvent(UUID userId, UUID messageId, LocalDateTime now) {
        ChatMessage m = locked(userId, messageId, INTENT_EVENT_PROPOSAL);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(PROPOSED));
        CreateNoteRequest req = new CreateNoteRequest();
        req.setTimestamp(now);
        req.setCarbs(0.0);
        req.setInsulin(0.0);
        req.setMeal("Event");
        req.setType(Note.TYPE_NORMAL);
        req.setComment(truncate(p.path("comment").asText(null), 500));
        req.setContextTags(p.path("tags").isArray() ? p.get("tags").toString() : "[]");
        req.setChatMessageId(m.getId());
        // An event is not food: no lookup, which inside this transaction would hold a connection on
        // USDA, Open Food Facts and the LLM for the comment text.
        req.setNutritionLookupDone(true);
        UUID noteId = notesService.createNote(userId, req).getId();
        p.put("state", CONFIRMED);
        p.put("confirmedAt", iso(now));
        p.put("noteId", noteId.toString());
        return save(m, p, noteId);
    }

    /**
     * Low re-check of a dose the user is about to choose (spec 6.6), e.g. the history banner's dose:
     * the dashboard forecast with that dose now and the planned meal at now + the planned pause (0 when
     * the plan has none), cropped as the pause search crops. Only a PLANNED plan (else 409) up to its
     * {@code doseValidUntil} ({@link DoseRecheck#PLAN_EXPIRED} after). A plan made stale or refused
     * returns that ({@link DoseRecheck#CGM_STALE} or its refusalCode), as for the advised dose. The max-bolus and below-3.9
     * refusals apply exactly as to the model dose, and a stale CGM refuses. Writes nothing.
     *
     * @param now           the assistant's server-now in the user's zone
     * @param serverInstant the same moment as an instant, for the CGM freshness check
     */
    @Transactional(readOnly = true)
    public DoseRecheck recheck(UUID userId, UUID messageId, double doseUnits, LocalDateTime now,
                               Instant serverInstant) {
        if (!Double.isFinite(doseUnits) || doseUnits <= 0) {
            throw badRequest("doseUnits must be greater than 0");
        }
        ChatMessage m = owned(repository.findById(messageId), userId, messageId, INTENT_MEAL_PLAN);
        ObjectNode p = history.readPayload(m);
        requireState(p, Set.of(PLANNED));
        JsonNode stored = p.path("plan");
        if (stored.path("stale").asBoolean(false)) return DoseRecheck.refused(DoseRecheck.CGM_STALE);
        if (stored.hasNonNull("refusalCode")) return DoseRecheck.refused(stored.get("refusalCode").asText());
        if (!p.hasNonNull("doseValidUntil") || now.isAfter(UserZones.parseWall(p.get("doseValidUntil").asText()))) {
            return DoseRecheck.refused(DoseRecheck.PLAN_EXPIRED);
        }
        UserSettingsDTO s = settings.getUserSettings(userId);
        if (s == null) return DoseRecheck.refused(DosingRefusalReason.SETTINGS_INVALID.name());
        if (doseUnits > calculator.maxBolusUnits(s)) {
            return DoseRecheck.refused(DosingRefusalReason.DOSE_EXCEEDS_MAX_BOLUS.name());
        }
        Optional<CgmReadingDTO> reading = freshness.freshReading(userId, serverInstant);
        if (reading.isEmpty()) return DoseRecheck.refused(DoseRecheck.CGM_STALE);
        double glucose = reading.get().mmol();
        if (glucose < HypoThresholds.HYPO_MMOL) {
            return DoseRecheck.refused(DosingRefusalReason.GLUCOSE_BELOW_SAFE_THRESHOLD.name());
        }
        JsonNode planned = p.path("meal");
        MealMacros meal = new MealMacros(planned.path("carbs").asDouble(0.0), planned.path("fat").asDouble(0.0),
                planned.path("protein").asDouble(0.0), planned.path("fiber").asDouble(0.0), nullable(planned, "gi"),
                plannedFoods(planned));
        JsonNode pause = p.path("plan").path("pause").path("pauseMinutes");
        List<PredictionPointDTO> curve = optimizer.forecastDose(userId, now, glucose, doseUnits, meal,
                pause.isNumber() ? pause.asInt() : 0);
        double min = PreBolusPauseOptimizer.min(curve);
        if (Double.isNaN(min)) return DoseRecheck.refused(DoseRecheck.FORECAST_UNAVAILABLE);
        return new DoseRecheck(curve, min, DoseRecheck.level(min), null);
    }

    /** The planned per-food breakdown on the card's meal; null for older cards that have none. */
    private List<NutritionSnapshot.FoodMassBreakdown> plannedFoods(JsonNode planned) {
        JsonNode n = planned.path("foods");
        if (!n.isArray()) return null;
        return objectMapper.convertValue(n, new com.fasterxml.jackson.core.type.TypeReference<>() { });
    }

    /** The dose was taken but the meal is not logged by tookAt + pause + 45 min. */
    public boolean overdue(ChatMessage m, LocalDateTime now) {
        ObjectNode p = history.readPayload(m);
        if (!TOOK.equals(p.path("state").asText()) || !p.hasNonNull("tookAt")) return false;
        LocalDateTime tookAt = UserZones.parseWall(p.get("tookAt").asText());
        return now.isAfter(tookAt.plusMinutes(p.path("pauseMinutes").asInt(0)).plus(OVERDUE_GRACE));
    }

    /** Local wall time as ISO-8601 with seconds always present, e.g. {@code 2026-10-31T12:00:00}. */
    public static String iso(LocalDateTime t) {
        return t.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    /**
     * A wall time on {@code zone} as the payload and the apps carry it: seconds and the offset, e.g.
     * {@code 2026-10-31T12:00:00+03:00}. Read stored times back with {@link UserZones#parseWall}, which
     * also takes the zone-less form of older rows.
     */
    public static String iso(LocalDateTime t, ZoneId zone) {
        return UserZones.formatWithOffset(t, zone);
    }

    // -- helpers -------------------------------------------------------------------------------

    /**
     * The injected dose is the plan's advice only when the plan had a dose (fresh CGM, no refusal),
     * the Took is not past {@code doseValidUntil}, and the entered dose equals the advised one.
     */
    private static boolean advisedDoseTaken(ObjectNode p, double doseUnits, LocalDateTime now) {
        JsonNode plan = p.path("plan");
        JsonNode advised = plan.path("doseUnits");
        if (!advised.isNumber() || plan.path("stale").asBoolean(false) || plan.hasNonNull("refusalCode")) {
            return false;
        }
        if (!p.hasNonNull("doseValidUntil") || now.isAfter(UserZones.parseWall(p.get("doseValidUntil").asText()))) {
            return false;
        }
        return Math.abs(advised.asDouble() - doseUnits) < 1e-9;
    }

    private ChatMessage locked(UUID userId, UUID messageId, String intent) {
        return owned(repository.findForUpdate(messageId), userId, messageId, intent);
    }

    private static ChatMessage owned(Optional<ChatMessage> found, UUID userId, UUID messageId, String intent) {
        ChatMessage m = found
                .filter(x -> userId.equals(x.getUserId()))
                .orElseThrow(() -> new ResourceNotFoundException("Chat message not found: " + messageId));
        if (m.getRole() != ChatMessage.Role.ASSISTANT || !intent.equals(m.getIntent())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This message does not support that action");
        }
        return m;
    }

    private static void requireState(ObjectNode p, Set<String> allowed) {
        String state = p.path("state").asText("");
        if (!allowed.contains(state)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Not allowed in state " + state);
        }
    }

    private ActionResult save(ChatMessage m, ObjectNode p, UUID noteId) {
        m.setPayload(p.toString());
        if (noteId != null) {
            List<UUID> ids = new ArrayList<>(history.readNoteIds(m));
            ids.add(noteId);
            m.setNoteIds(history.writeNoteIds(ids));
        }
        history.save(m);
        return new ActionResult(m.getId(), p.path("state").asText(), noteId, p);
    }

    private static void validate(MealMacros meal) {
        check(meal.carbs(), MAX_CARBS_G, "carbs");
        check(meal.fat(), MAX_FAT_PROTEIN_G, "fat");
        check(meal.protein(), MAX_FAT_PROTEIN_G, "protein");
        check(meal.fiber(), MAX_FIBER_G, "fiber");
        if (meal.gi() != null && (!Double.isFinite(meal.gi()) || meal.gi() < 0 || meal.gi() > 100)) {
            throw badRequest("gi must be between 0 and 100");
        }
        if (meal.carbs() + meal.fat() + meal.protein() <= 0) {
            throw badRequest("The meal needs carbs, fat or protein");
        }
    }

    private static void check(double v, double max, String name) {
        if (!Double.isFinite(v) || v < 0 || v > max) {
            throw badRequest(name + " must be between 0 and " + (int) max + " g");
        }
    }

    private static double pick(Double edited, JsonNode planned, String field) {
        if (edited != null) return edited;
        return planned.path(field).asDouble(0.0);
    }

    private static Double nullable(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isNumber() ? v.asDouble() : null;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** {@code notes.meal} is varchar(50); prefer plan item names, else description without gram weights. */
    static String mealTitle(List<String> foods) {
        if (foods == null || foods.isEmpty()) return "Meal";
        return truncate(String.join(", ", foods), 50);
    }

    static List<String> foodNames(JsonNode p) {
        List<String> names = new ArrayList<>();
        JsonNode items = p.path("items");
        if (items.isArray()) {
            for (JsonNode i : items) {
                String n = i.path("name").asText("").trim();
                if (!n.isEmpty()) names.add(n);
            }
        }
        if (!names.isEmpty()) return names;
        String desc = p.path("description").asText(null);
        if (desc == null || desc.isBlank()) return names;
        String lower = desc.trim().toLowerCase();
        if (lower.equals("meal") || lower.equals("meal photo")) return names;
        for (String part : desc.split(",")) {
            String cleaned = part.replaceAll("(?i)\\s*\\d+(?:\\.\\d+)?\\s*g\\b", "").trim();
            cleaned = cleaned.replaceAll("(?i)^\\d+(?:\\.\\d+)?\\s*g\\s+", "").trim();
            if (!cleaned.isEmpty()) names.add(cleaned);
        }
        return names;
    }

    private String json(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
