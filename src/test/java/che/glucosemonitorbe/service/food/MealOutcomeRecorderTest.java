package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.assistant.chat.ChatHistoryService;
import che.glucosemonitorbe.assistant.chat.ChatMessage;
import che.glucosemonitorbe.assistant.chat.ChatMessageRepository;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.MealFoodOutcome;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.MealFoodOutcomeRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.UserSettingsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MealOutcomeRecorderTest {

    private static final ZoneId ZONE = ZoneOffset.UTC;
    private static final UUID USER = UUID.randomUUID();
    private static final LocalDateTime MEAL_AT = LocalDateTime.of(2026, 12, 3, 18, 12);
    private static final Instant NOW = MEAL_AT.plusHours(6).toInstant(ZoneOffset.UTC);

    private final FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);
    private final UserRepository users = mock(UserRepository.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private final CgmReadingRepository cgm = mock(CgmReadingRepository.class);
    private final MealFoodOutcomeRepository outcomes = mock(MealFoodOutcomeRepository.class);
    private final UserFoodResponseRepository foodRows = mock(UserFoodResponseRepository.class);
    private final FoodResponseService shares = mock(FoodResponseService.class);
    private final ChatMessageRepository chat = mock(ChatMessageRepository.class);
    private final ChatHistoryService chatHistory = mock(ChatHistoryService.class);
    private final DigitalTwinCalibrationService twin = mock(DigitalTwinCalibrationService.class);
    private final UserSettingsService settings = mock(UserSettingsService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final MealOutcomeRecorder recorder = new MealOutcomeRecorder(toggles, users, notes, cgm, outcomes,
            foodRows, shares, chat, chatHistory, twin, settings);

    @BeforeEach
    void on() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(true);
        when(twin.resolveUserZone(any(), eq(USER))).thenReturn(ZONE);
        when(cgm.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(flatSix(MEAL_AT));
    }

    private static List<CgmReading> flatSix(LocalDateTime from) {
        List<CgmReading> out = new ArrayList<>();
        long start = from.toInstant(ZoneOffset.UTC).toEpochMilli();
        for (int m = 0; m <= 240; m += 5) {
            out.add(CgmReading.builder().userId(USER).dateTimestamp(start + m * 60_000L).sgv(108).build()); // 6.0 mmol/L
        }
        return out;
    }

    private static Note meal(LocalDateTime at, double carbs) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setUserId(USER);
        n.setTimestamp(at);
        n.setCarbs(carbs);
        return n;
    }

    private static Note bolus(LocalDateTime at, double units) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setUserId(USER);
        n.setTimestamp(at);
        n.setInsulin(units);
        return n;
    }

    private MealFoodOutcome savedRow() {
        ArgumentCaptor<MealFoodOutcome> c = ArgumentCaptor.forClass(MealFoodOutcome.class);
        verify(outcomes).save(c.capture());
        return c.getValue();
    }

    /**
     * Food 7's row, APPLIED, last refitted at {@code userWall} on the user's clock (UTC here); the row's
     * {@code updated_at} is stored on the server clock, as the nightly refit writes it.
     */
    private void appliedRowRefitAt(LocalDateTime userWall) {
        LocalDateTime serverWall = LocalDateTime.ofInstant(userWall.toInstant(ZoneOffset.UTC), ZoneId.systemDefault());
        when(foodRows.findById(new UserFoodResponse.Key(USER, 7L))).thenReturn(Optional.of(UserFoodResponse.builder()
                .userId(USER).foodId(7L).status(FoodStatus.APPLIED).updatedAt(serverWall).build()));
    }

    /** A manual meal of food 7 with a bolus 10 min before it. */
    private Note food7Meal() {
        Note meal = meal(MEAL_AT, 40);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any()))
                .thenReturn(List.of(bolus(MEAL_AT.minusMinutes(10), 4), meal));
        when(shares.sharesOf(meal)).thenReturn(List.of(new FoodShare("7", 40)));
        return meal;
    }

    @Test
    void foodStatusIsStoredForAMealEatenAfterTheRowsLastRefit() {
        food7Meal();
        appliedRowRefitAt(MEAL_AT.minusMinutes(1));

        recorder.recordDue(USER, NOW);

        assertThat(savedRow().getFoodStatus()).isEqualTo(FoodStatus.APPLIED);
        assertThat(savedRow().getMainFoodId()).isEqualTo(7L);
    }

    @Test
    void foodStatusIsUnknownForAMealEatenBeforeTheRowsLastRefit() {
        // R26: the row was refitted after this meal, so its status may not be the one the meal was eaten under.
        food7Meal();
        appliedRowRefitAt(MEAL_AT.plusMinutes(1));

        recorder.recordDue(USER, NOW);

        assertThat(savedRow().getFoodStatus()).isNull();
        assertThat(savedRow().getMainFoodId()).isEqualTo(7L);
    }

    @Test
    void recordsChatMealWithSuggestedAndObservedWait() {
        Note meal = meal(MEAL_AT, 40);
        UUID msgId = UUID.randomUUID();
        meal.setChatMessageId(msgId);
        ChatMessage msg = new ChatMessage();
        ObjectNode payload = mapper.createObjectNode();
        payload.putObject("plan").putObject("pause").put("pauseMinutes", 10).put("personalFoodId", 7);
        payload.put("tookAt", "2026-12-03T18:00:00").put("eatenAt", "2026-12-03T18:12:00");
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(chat.findById(msgId)).thenReturn(Optional.of(msg));
        when(chatHistory.readPayload(msg)).thenReturn(payload);
        when(shares.sharesOf(meal)).thenReturn(List.of(new FoodShare("7", 40)));
        appliedRowRefitAt(MEAL_AT.minusHours(14));

        assertThat(recorder.recordDue(USER, NOW)).isEqualTo(1);

        MealFoodOutcome row = savedRow();
        assertThat(row.getNoteId()).isEqualTo(meal.getId());
        assertThat(row.getMealAt()).isEqualTo(MEAL_AT);
        assertThat(row.getSuggestedWaitMin()).isEqualTo(10);
        assertThat(row.getObservedWaitMin()).isEqualTo(12);
        assertThat(row.getWaitFollowed()).isTrue();
        assertThat(row.getPersonalCurveWait()).isTrue();
        assertThat(row.getMainFoodId()).isEqualTo(7L);
        assertThat(row.getFoodStatus()).isEqualTo(FoodStatus.APPLIED);
        assertThat(row.getMinutesTight()).isEqualTo(240);
        assertThat(row.getMinutesInRange()).isEqualTo(240);
        assertThat(row.getMinutesUnder()).isZero();
        assertThat(row.getCgmCoverage()).isEqualTo(1.0);
        assertThat(row.getPeak0120()).isEqualTo(6.0, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    void observedWaitReadsPayloadTimesWithAnOffset_andAnOlderZoneLessOne() {
        Note meal = meal(MEAL_AT, 40);
        UUID msgId = UUID.randomUUID();
        meal.setChatMessageId(msgId);
        ChatMessage msg = new ChatMessage();
        ObjectNode payload = mapper.createObjectNode();
        payload.putObject("plan").putObject("pause").put("pauseMinutes", 10).put("personalFoodId", 7);
        // A plan taken before the wire change and eaten after it: one of each form.
        payload.put("tookAt", "2026-12-03T18:00:00").put("eatenAt", "2026-12-03T18:12:00+03:00");
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(chat.findById(msgId)).thenReturn(Optional.of(msg));
        when(chatHistory.readPayload(msg)).thenReturn(payload);
        when(shares.sharesOf(meal)).thenReturn(List.of(new FoodShare("7", 40)));
        appliedRowRefitAt(MEAL_AT.minusHours(14));

        recorder.recordDue(USER, NOW);

        assertThat(savedRow().getObservedWaitMin()).isEqualTo(12);
    }

    @Test
    void chatMealWithoutPersonalFoodIdOrFarWaitIsNotFollowed() {
        Note meal = meal(MEAL_AT, 40);
        UUID msgId = UUID.randomUUID();
        meal.setChatMessageId(msgId);
        ChatMessage msg = new ChatMessage();
        ObjectNode payload = mapper.createObjectNode();
        payload.putObject("plan").putObject("pause").put("pauseMinutes", 15).putNull("personalFoodId");
        payload.put("tookAt", "2026-12-03T18:00:00").put("eatenAt", "2026-12-03T18:05:00");
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(chat.findById(msgId)).thenReturn(Optional.of(msg));
        when(chatHistory.readPayload(msg)).thenReturn(payload);
        when(shares.sharesOf(meal)).thenReturn(List.of());

        recorder.recordDue(USER, NOW);

        MealFoodOutcome row = savedRow();
        assertThat(row.getPersonalCurveWait()).isFalse();
        assertThat(row.getWaitFollowed()).isFalse();
        assertThat(row.getMainFoodId()).isNull();
        assertThat(row.getFoodStatus()).isNull();
    }

    @Test
    void manualMealUsesLatestBolusWithin60Min() {
        Note meal = meal(MEAL_AT, 40);
        Note early = bolus(MEAL_AT.minusMinutes(50), 4);
        Note late = bolus(MEAL_AT.minusMinutes(9), 2);
        Note tooOld = bolus(MEAL_AT.minusMinutes(90), 3);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any()))
                .thenReturn(List.of(tooOld, early, late, meal));
        when(shares.sharesOf(meal)).thenReturn(List.of());

        assertThat(recorder.recordDue(USER, NOW)).isEqualTo(1);

        MealFoodOutcome row = savedRow();
        assertThat(row.getObservedWaitMin()).isEqualTo(9);
        assertThat(row.getSuggestedWaitMin()).isNull();
        assertThat(row.getPersonalCurveWait()).isFalse();
        assertThat(row.getWaitFollowed()).isNull();
    }

    @Test
    void skipsMealsYoungerThan4hAndAlreadyRecorded() {
        Note young = meal(NOW.atZone(ZONE).toLocalDateTime().minusHours(3), 40);
        Note recorded = meal(MEAL_AT, 40);
        Note small = meal(MEAL_AT.minusHours(1), 10);
        Note old = meal(NOW.atZone(ZONE).toLocalDateTime().minusHours(49), 40);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any()))
                .thenReturn(List.of(young, recorded, small, old));
        when(outcomes.existsByNoteId(recorded.getId())).thenReturn(true);

        assertThat(recorder.recordDue(USER, NOW)).isZero();
        verify(outcomes, never()).save(any());
    }

    @Test
    void mealWithoutUsableCgmIsNotRecorded() {
        Note meal = meal(MEAL_AT, 40);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(cgm.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(List.of());

        assertThat(recorder.recordDue(USER, NOW)).isZero();
        verify(outcomes, never()).save(any());
    }

    @Test
    void aMealWithoutCgmInItsFirstTwoHoursIsNotRecorded() {   // C13: no peak, so retried, never a fake 0
        Note meal = meal(MEAL_AT, 40);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(cgm.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(flatSix(MEAL_AT.plusMinutes(125)).stream()
                        .filter(r -> r.getDateTimestamp() <= MEAL_AT.plusMinutes(240).toInstant(ZoneOffset.UTC).toEpochMilli())
                        .toList());

        assertThat(recorder.recordDue(USER, NOW)).isZero();
        verify(outcomes, never()).save(any());
    }

    @Test
    void aNegativeObservedWaitIsStoredAsUnknown() {   // C13: eaten 8 min before the insulin was taken
        Note meal = meal(MEAL_AT, 40);
        UUID msgId = UUID.randomUUID();
        meal.setChatMessageId(msgId);
        ChatMessage msg = new ChatMessage();
        ObjectNode payload = mapper.createObjectNode();
        payload.putObject("plan").putObject("pause").put("pauseMinutes", 10);
        payload.put("tookAt", "2026-12-03T18:20:00").put("eatenAt", "2026-12-03T18:12:00");
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal));
        when(chat.findById(msgId)).thenReturn(Optional.of(msg));
        when(chatHistory.readPayload(msg)).thenReturn(payload);
        when(shares.sharesOf(meal)).thenReturn(List.of());

        assertThat(recorder.recordDue(USER, NOW)).isEqualTo(1);

        MealFoodOutcome row = savedRow();
        assertThat(row.getSuggestedWaitMin()).isEqualTo(10);
        assertThat(row.getObservedWaitMin()).isNull();
        assertThat(row.getWaitFollowed()).isNull();
    }

    @Test
    void aConcurrentDuplicateIsSkippedAndTheOthersContinue() {
        Note a = meal(MEAL_AT, 40);
        Note b = meal(MEAL_AT.minusHours(1), 40);
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(a, b));
        when(cgm.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(flatSix(MEAL_AT.minusHours(1)));
        when(outcomes.save(any())).thenThrow(new DataIntegrityViolationException("dup")).thenAnswer(i -> i.getArgument(0));

        assertThat(recorder.recordDue(USER, NOW)).isEqualTo(1);
        verify(outcomes, times(2)).save(any());
    }

    @Test
    void allRealUsersSurvivesAFailingUserAndSumsRows() {
        User bad = new User();
        bad.setId(UUID.randomUUID());
        User good = new User();
        good.setId(USER);
        when(users.findByEmailNotLike(DigitalTwinCalibrationService.SEED_EMAIL_PATTERN)).thenReturn(List.of(bad, good));
        when(twin.resolveUserZone(any(), eq(bad.getId()))).thenThrow(new IllegalStateException("boom"));
        when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of(meal(MEAL_AT, 40)));

        assertThat(recorder.recordAllRealUsers(NOW)).isEqualTo(1);
    }

    @Test
    void offSwitchRecordsNothing() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(false);

        assertThat(recorder.recordDue(USER, NOW)).isZero();
        assertThat(recorder.recordAllRealUsers(NOW)).isZero();

        verifyNoInteractions(users, notes, cgm, outcomes, foodRows, shares, chat, chatHistory, settings);
    }
}
