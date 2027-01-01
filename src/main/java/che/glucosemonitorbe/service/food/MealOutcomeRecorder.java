package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.assistant.chat.ChatHistoryService;
import che.glucosemonitorbe.assistant.chat.ChatMessageRepository;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.MealFoodOutcome;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.hovorka.learning.food.MealOutcomeMetrics;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.MealFoodOutcomeRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.CgmArtifactFilter;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Switch C, nightly: stores what really happened in the 4 h after each meal (peak, minutes tight / in
 * range / under, CGM coverage) with the wait that was suggested and the wait that was observed, so the
 * owner can compare a food before and after it became APPLIED on followed waits. Runs before tonight's food
 * refit, and stores the food's status only for a meal eaten after the row's last refit (R26). Reporting only:
 * nothing reads these rows back into the model. Each row is one save; a meal with no usable CGM is retried later.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MealOutcomeRecorder {

    static final double MIN_MEAL_CARBS = 15.0;
    static final double MAIN_FOOD_SHARE = 0.6;
    static final Duration LOOKBACK = Duration.ofHours(48);
    static final Duration WINDOW = Duration.ofMinutes(MealOutcomeMetrics.WINDOW_MIN);
    static final long BOLUS_LOOKBACK_MIN = 60;
    static final int FOLLOWED_TOLERANCE_MIN = 5;

    private final FeatureToggleConfig toggles;
    private final UserRepository userRepository;
    private final NoteRepository noteRepository;
    private final CgmReadingRepository cgmReadingRepository;
    private final MealFoodOutcomeRepository outcomeRepository;
    private final UserFoodResponseRepository foodResponseRepository;
    private final FoodResponseService foodResponseService;
    private final ChatMessageRepository chatMessageRepository;
    private final ChatHistoryService chatHistoryService;
    private final DigitalTwinCalibrationService twinCalibration;
    private final UserSettingsService userSettingsService;

    /** Suggested wait, personal-curve flag and observed wait of one meal. */
    private record Waits(Integer suggested, boolean personal, Integer observed) {}

    /** Every real (non-seed) user; a failing user is logged and skipped. Returns the rows written. */
    public int recordAllRealUsers(Instant now) {
        if (!toggles.isPersonalFoodResponseEnabled()) return 0;
        int written = 0, failed = 0;
        List<User> users = userRepository.findByEmailNotLike(DigitalTwinCalibrationService.SEED_EMAIL_PATTERN);
        for (User user : users) {
            try {
                written += recordDue(user.getId(), now);
            } catch (Exception e) {
                failed++;
                log.warn("Meal outcome recording failed for user {}", user.getId(), e);
            }
        }
        log.info("Meal outcome batch (real users): total={}, rows={}, failed={}", users.size(), written, failed);
        return written;
    }

    /** Records the user's due meals (4–48 h old, not yet recorded). Returns the rows written. */
    public int recordDue(UUID userId, Instant now) {
        if (!toggles.isPersonalFoodResponseEnabled()) return 0;
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        ZoneId zone = twinCalibration.resolveUserZone(settings, userId);
        LocalDateTime nowWall = LocalDateTime.ofInstant(now, zone);
        LocalDateTime from = nowWall.minus(LOOKBACK);
        LocalDateTime to = nowWall.minus(WINDOW);
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(
                userId, from.minusMinutes(BOLUS_LOOKBACK_MIN), nowWall);
        List<Note> due = new ArrayList<>();
        for (Note n : notes) {
            LocalDateTime at = n.getTimestamp();
            if (at == null || at.isBefore(from) || at.isAfter(to)) continue;
            if (n.getCarbs() == null || n.getCarbs() < MIN_MEAL_CARBS || n.isLongActing()) continue;
            if (!outcomeRepository.existsByNoteId(n.getId())) due.add(n);
        }
        if (due.isEmpty()) return 0;

        long firstMealMs = PredictionReplayEngine.toEpochMs(from, zone);
        List<Reading> cgm = new ArrayList<>();
        for (CgmReading r : CgmArtifactFilter.clean(cgmReadingRepository
                .findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(userId, firstMealMs - 1))) {
            cgm.add(new Reading(r.getDateTimestamp(), r.getSgv() / GlucoseConversion.MGDL_PER_MMOL));
        }
        int written = 0;
        for (Note meal : due) {
            if (record(userId, meal, notes, cgm, zone, nowWall)) written++;
        }
        return written;
    }

    private boolean record(UUID userId, Note meal, List<Note> notes, List<Reading> cgm, ZoneId zone,
                           LocalDateTime nowWall) {
        long mealMs = PredictionReplayEngine.toEpochMs(meal.getTimestamp(), zone);
        MealOutcomeMetrics.Outcome o = MealOutcomeMetrics.of(mealMs, cgm);
        // No usable CGM, or none in the first 2 h (no real peak): retried while the meal is in the window.
        if (o.countedMinutes() == 0 || !o.hasPeak()) return false;

        Optional<FoodShare> main = FoodShares.main(foodResponseService.sharesOf(meal), MAIN_FOOD_SHARE);
        Long foodId = main.map(FoodShare::foodKey).map(MealOutcomeRecorder::parseLong).orElse(null);
        FoodStatus status = foodId == null ? null : foodResponseRepository
                .findById(new UserFoodResponse.Key(userId, foodId))
                .filter(row -> refitBefore(row, mealMs)).map(UserFoodResponse::getStatus).orElse(null);
        Waits w = waits(meal, notes);
        Boolean followed = w.suggested() == null || w.observed() == null ? null
                : Math.abs(w.observed() - w.suggested()) <= FOLLOWED_TOLERANCE_MIN;
        try {
            outcomeRepository.save(MealFoodOutcome.builder()
                    .userId(userId).noteId(meal.getId()).mealAt(meal.getTimestamp())
                    .mainFoodId(foodId).foodStatus(status).personalCurveWait(w.personal())
                    .suggestedWaitMin(w.suggested()).observedWaitMin(w.observed()).waitFollowed(followed)
                    .peak0120(o.peak0to120()).minutesTight(o.minutesTight()).minutesInRange(o.minutesInRange())
                    .minutesUnder(o.minutesUnder()).cgmCoverage(o.coverage()).recordedAt(nowWall).build());
            return true;
        } catch (DataIntegrityViolationException e) {
            log.info("Meal outcome for note {} already recorded concurrently", meal.getId(), e);
            return false;
        }
    }

    /**
     * R26: a food row's status is the one a meal was eaten under only when the row's last refit came before
     * the meal. {@code updated_at} is written with {@code LocalDateTime.now()} on the server clock, so it is
     * read in the server zone; the meal is on the user's clock (already converted to {@code mealMs}). A meal
     * eaten before the last refit (the ~4 h before the previous nightly run) gets no status: unknown.
     */
    private static boolean refitBefore(UserFoodResponse row, long mealMs) {
        LocalDateTime refit = row.getUpdatedAt();
        return refit != null && mealMs > refit.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private Waits waits(Note meal, List<Note> notes) {
        Integer suggested = null;
        boolean personal = false;
        if (meal.getChatMessageId() != null) {
            JsonNode payload = chatMessageRepository.findById(meal.getChatMessageId())
                    .map(this::payloadOrEmpty).orElse(null);
            if (payload != null) {
                JsonNode pause = payload.path("plan").path("pause");
                suggested = pause.path("pauseMinutes").isNumber() ? pause.path("pauseMinutes").asInt() : null;
                personal = !pause.path("personalFoodId").isMissingNode() && !pause.path("personalFoodId").isNull();
                Integer observed = minutesBetween(payload.path("tookAt"), payload.path("eatenAt"));
                // Eaten before the insulin was taken: not a wait, stored as unknown.
                if (observed != null) return new Waits(suggested, personal, observed < 0 ? null : observed);
            }
        }
        // Manual meal, or a chat meal whose payload lacks both times: the latest rapid bolus before it.
        return new Waits(suggested, personal, observedFromBolus(meal, notes));
    }

    private JsonNode payloadOrEmpty(che.glucosemonitorbe.assistant.chat.ChatMessage m) {
        try {
            return chatHistoryService.readPayload(m);
        } catch (RuntimeException e) {
            log.warn("Unreadable payload on chat message {}", m.getId(), e);
            return null;
        }
    }

    private static Integer observedFromBolus(Note meal, List<Note> notes) {
        LocalDateTime at = meal.getTimestamp();
        LocalDateTime latest = null;
        for (Note n : notes) {
            LocalDateTime t = n.getTimestamp();
            if (t == null || n.isLongActing() || n.getInsulin() == null || n.getInsulin() <= 0) continue;
            if (t.isAfter(at) || t.isBefore(at.minusMinutes(BOLUS_LOOKBACK_MIN))) continue;
            if (latest == null || t.isAfter(latest)) latest = t;
        }
        return latest == null ? null : (int) ChronoUnit.MINUTES.between(latest, at);
    }

    private static Integer minutesBetween(JsonNode from, JsonNode to) {
        try {
            if (!from.isTextual() || !to.isTextual()) return null;
            return (int) ChronoUnit.MINUTES.between(
                    UserZones.parseWall(from.asText()), UserZones.parseWall(to.asText()));
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static Long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
