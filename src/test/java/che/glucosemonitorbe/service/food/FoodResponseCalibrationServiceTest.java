package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.Regime;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The nightly per-food fit: loading, clean meals, learning over a stub replay, persisting rows. */
class FoodResponseCalibrationServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final long MIN_MS = 60_000L;
    private static final long DAY_MS = 86_400_000L;
    private static final FoodFactor TRUTH_7 = new FoodFactor(0.8, 1.3);

    private final CgmReadingRepository cgmRepo = mock(CgmReadingRepository.class);
    private final NoteRepository noteRepo = mock(NoteRepository.class);
    private final UserRepository userRepo = mock(UserRepository.class);
    private final UserFoodResponseRepository foodRepo = mock(UserFoodResponseRepository.class);
    private final FoodResponseService foods = mock(FoodResponseService.class);
    private final DigitalTwinService twins = mock(DigitalTwinService.class);
    private final DigitalTwinCalibrationService twinCalibration = mock(DigitalTwinCalibrationService.class);
    private final UserSettingsService settings = mock(UserSettingsService.class);
    private final FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);

    private final List<Note> notes = new ArrayList<>();
    private final Map<Note, List<FoodShare>> sharesByNote = new IdentityHashMap<>();
    private final List<CgmReading> readings = new ArrayList<>();
    private final SyntheticReplay replay = new SyntheticReplay();
    private final List<TwinScales> scalesGiven = new ArrayList<>();

    private FoodResponseCalibrationService service;
    private long nowMs;

    @BeforeEach
    void setUp() {
        nowMs = Instant.now().truncatedTo(ChronoUnit.MINUTES).toEpochMilli();
        service = new FoodResponseCalibrationService(cgmRepo, noteRepo, userRepo, foodRepo, foods, twins,
                twinCalibration, null, null, null, null, null, settings, toggles,
                mock(PlatformTransactionManager.class));
        service.replayFactory = (window, scales) -> {
            scalesGiven.add(scales);
            return replay;
        };
        when(twinCalibration.resolveUserZone(any(), any())).thenReturn(ZoneOffset.UTC);
        when(noteRepo.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(notes);
        when(cgmRepo.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(eq(USER), anyLong()))
                .thenReturn(readings);
        when(foods.sharesOf(any())).thenAnswer(inv -> sharesByNote.getOrDefault(inv.getArgument(0), List.of()));
        when(foods.appliedFactors(USER)).thenReturn(Map.of());
        when(twins.activeScales(USER)).thenReturn(Optional.empty());
    }

    private void switchesOn() {
        when(toggles.isPersonalFoodResponseEnabled()).thenReturn(true);
        when(toggles.isGammaAbsorptionEnabled()).thenReturn(true);
        when(toggles.isNutritionAwarePredictionEnabled()).thenReturn(true);
    }

    // -- Fixtures -------------------------------------------------------------------------------

    /**
     * Each meal belongs to one food. Its 36 samples (5..180 min) carry
     * error = a(h)·(strength − truth strength) + b(h)·(speed − truth speed) + noise, the factor taken
     * from the map passed in (neutral when absent), noise seeded by the meal alone.
     */
    private static final class SyntheticReplay implements FoodResponseLearner.MealReplay {
        private final Map<Long, String> foodOfMeal = new HashMap<>();
        private final Map<String, FoodFactor> truth = new HashMap<>();
        final List<Map<String, FoodFactor>> calls = new ArrayList<>();

        void meal(long epochMs, String food, FoodFactor truthFactor) {
            foodOfMeal.put(epochMs, food);
            truth.put(food, truthFactor);
        }

        @Override
        public List<AnchorSample> replay(long meal, Map<String, FoodFactor> factors) {
            calls.add(Map.copyOf(factors));
            String food = foodOfMeal.get(meal);
            FoodFactor f = factors.getOrDefault(food, FoodFactor.NEUTRAL);
            FoodFactor t = truth.get(food);
            Random noise = new Random(meal);
            List<AnchorSample> out = new ArrayList<>(FoodResponseLearner.SAMPLES_PER_MEAL);
            for (int h = 5; h <= 180; h += 5) {
                double error = 4.0 * h / 180.0 * (f.strength() - t.strength())
                        - 3.0 * Math.sin(Math.PI * h / 180.0) * (f.speed() - t.speed())
                        + 0.1 * noise.nextGaussian();
                double actual = 8.0 + h / 60.0;
                out.add(new AnchorSample(h, actual + error, actual, 8.0, Regime.MEAL, 12));
            }
            return out;
        }
    }

    private static LocalDateTime wall(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    }

    /** A bolused meal of {@code carbs} g, all of one catalog food, with CGM every 5 min for 3 h after it. */
    private long cleanMeal(long epochMs, String food, FoodFactor truth) {
        Note n = new Note();
        n.setTimestamp(wall(epochMs));
        n.setCarbs(40.0);
        n.setInsulin(4.0);
        notes.add(n);
        sharesByNote.put(n, List.of(new FoodShare(food, 40.0)));
        for (long t = epochMs - 10 * MIN_MS; t <= epochMs + 185 * MIN_MS; t += 5 * MIN_MS) {
            CgmReading r = new CgmReading();
            r.setSgv(140);
            r.setDateTimestamp(t);
            readings.add(r);
        }
        replay.meal(epochMs, food, truth);
        return epochMs;
    }

    /** {@code count} clean meals of {@code food}, one a day, starting {@code daysAgo} days back. */
    private void cleanMeals(String food, FoodFactor truth, int count, int daysAgo) {
        for (int i = 0; i < count; i++) {
            cleanMeal(nowMs - (daysAgo - i) * DAY_MS, food, truth);
        }
    }

    private List<UserFoodResponse> savedRows() {
        ArgumentCaptor<UserFoodResponse> rows = ArgumentCaptor.forClass(UserFoodResponse.class);
        verify(foodRepo, atLeastOnce()).save(rows.capture());
        return rows.getAllValues();
    }

    private static UserFoodResponse row(List<UserFoodResponse> rows, long foodId) {
        return rows.stream().filter(r -> r.getFoodId() == foodId).findFirst().orElseThrow();
    }

    // -- Tests ----------------------------------------------------------------------------------

    @Test
    void offSwitchDoesNothing() {
        cleanMeals("7", TRUTH_7, 6, 120);
        assertThat(service.calibrateUser(USER)).isNull();                  // all off
        // R15: any one of C, Gamma or nutrition-aware off is off.
        for (int off = 0; off < 3; off++) {
            when(toggles.isPersonalFoodResponseEnabled()).thenReturn(off != 0);
            when(toggles.isGammaAbsorptionEnabled()).thenReturn(off != 1);
            when(toggles.isNutritionAwarePredictionEnabled()).thenReturn(off != 2);
            assertThat(service.calibrateUser(USER)).isNull();
            assertThat(service.calibrateAllRealUsers()).isZero();
        }
        verifyNoInteractions(foodRepo, noteRepo, cgmRepo, userRepo);
        assertThat(replay.calls).isEmpty();
    }

    @Test
    void persistsOneRowPerFoodWithStatusAndGammaModel() {
        switchesOn();
        cleanMeals("7", TRUTH_7, 6, 120);                 // older than 90 days: normalization stays neutral
        cleanMeals("8", FoodFactor.NEUTRAL, 6, 140);
        cleanMeals("9", TRUTH_7, 2, 160);

        Map<String, FoodFit> fits = service.calibrateUser(USER);

        assertThat(fits).containsOnlyKeys("7", "8", "9");
        List<UserFoodResponse> rows = savedRows();
        assertThat(rows).extracting(UserFoodResponse::getFoodId).containsExactlyInAnyOrder(7L, 8L, 9L);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.getUserId()).isEqualTo(USER);
            assertThat(r.getAbsorptionModel()).isEqualTo("GAMMA");
            assertThat(r.getUpdatedAt()).isNotNull();
        });
        UserFoodResponse applied = row(rows, 7);
        assertThat(applied.getStatus()).isEqualTo(FoodStatus.APPLIED);
        assertThat(applied.getCleanMeals()).isEqualTo(6);
        assertThat(applied.getStrengthScale()).isCloseTo(1.3, within(0.08));
        assertThat(applied.getSpeedScale()).isCloseTo(0.8, within(0.08));
        assertThat(applied.getMaePersonal()).isLessThanOrEqualTo(0.9 * applied.getMaeCatalog());
        assertThat(row(rows, 8).getStatus()).isEqualTo(FoodStatus.NOT_BETTER);
        UserFoodResponse learning = row(rows, 9);
        assertThat(learning.getStatus()).isEqualTo(FoodStatus.LEARNING);
        assertThat(learning.getCleanMeals()).isEqualTo(2);
        assertThat(learning.getSpeedScale()).isEqualTo(1.0);
        assertThat(learning.getStrengthScale()).isEqualTo(1.0);
        assertThat(learning.getMaeCatalog()).isNull();
        assertThat(learning.getMaePersonal()).isNull();

        InOrder order = inOrder(foodRepo, foods);
        order.verify(foodRepo).deleteByUserIdAndFoodIdNotIn(eq(USER), eq(Set.of(7L, 8L, 9L)));
        order.verify(foods).invalidate(USER);
        verify(foodRepo, never()).deleteByUserId(any());
    }

    @Test
    void usesNeutralScalesWhenTwinNotApplied() {
        switchesOn();
        cleanMeals("7", TRUTH_7, 3, 120);
        service.calibrateUser(USER);
        assertThat(scalesGiven).containsExactly(TwinScales.neutral());

        TwinScales applied = TwinScales.of(1.2, 0.9);
        when(twins.activeScales(USER)).thenReturn(Optional.of(applied));
        service.calibrateUser(USER);
        assertThat(scalesGiven).containsExactly(TwinScales.neutral(), applied);
    }

    @Test
    void storedPersonWideSpeedIsReplayedOnlyWithSwitchB() {   // live applies tMaxGScale only with B and Gamma on
        switchesOn();
        cleanMeals("7", TRUTH_7, 3, 120);
        when(twins.activeScales(USER)).thenReturn(Optional.of(new TwinScales(1.2, 0.9, 1.4, 1.1)));

        when(toggles.isTwinAbsorptionSpeedEnabled()).thenReturn(false);
        service.calibrateUser(USER);
        when(toggles.isTwinAbsorptionSpeedEnabled()).thenReturn(true);
        service.calibrateUser(USER);

        assertThat(scalesGiven).containsExactly(new TwinScales(1.2, 0.9, 1.0, 1.1), new TwinScales(1.2, 0.9, 1.4, 1.1));
    }

    @Test
    void holdsLastNightsAppliedFactorsFixed() {
        switchesOn();
        FoodFactor lastNight = new FoodFactor(1.2, 0.9);
        when(foods.appliedFactors(USER)).thenReturn(Map.of("8", lastNight));
        cleanMeals("7", TRUTH_7, 3, 120);
        service.calibrateUser(USER);
        assertThat(replay.calls).isNotEmpty().allSatisfy(f -> assertThat(f).containsEntry("8", lastNight));
    }

    @Test
    void normalizesOverTheLast90DaysOfMealCarbs() {
        switchesOn();
        cleanMeals("7", TRUTH_7, 6, 60);                  // within 90 days and all of the user's carbs
        Map<String, FoodFit> fits = service.calibrateUser(USER);
        // The food is the person's whole diet, so its fitted factor is the person-wide mean: rescaled to 1.0.
        assertThat(fits.get("7").factor().strength()).isCloseTo(1.0, within(1e-9));
        assertThat(fits.get("7").factor().speed()).isCloseTo(1.0, within(1e-9));
    }

    @Test
    void deletesRowsForFoodsWithNoCleanMealLeft() {
        switchesOn();
        cleanMeals("7", TRUTH_7, 2, 120);
        service.calibrateUser(USER);
        verify(foodRepo).deleteByUserIdAndFoodIdNotIn(USER, Set.of(7L));
        verify(foodRepo, never()).deleteByUserId(any());

        // No clean meal left (an unbolused meal teaches nothing): every row goes, nothing is returned.
        notes.forEach(n -> n.setInsulin(0.0));
        clearInvocations(foodRepo, foods);
        assertThat(service.calibrateUser(USER)).isNull();
        verify(foodRepo).deleteByUserId(USER);
        verify(foodRepo, never()).deleteByUserIdAndFoodIdNotIn(any(), anyCollection());
        verify(foodRepo, never()).save(any());
        verify(foods).invalidate(USER);
    }

    @Test
    void noKeyedCandidateMealSkipsTheCgmLoadAndRemovesTheRows() {   // R24
        switchesOn();
        note(nowMs - 3 * DAY_MS, 40.0, List.of());                                  // no breakdown
        note(nowMs - 2 * DAY_MS, 40.0, List.of(new FoodShare(null, 40.0)));        // only unkeyed carbs
        note(nowMs - DAY_MS, 10.0, List.of(new FoodShare("7", 10.0)));             // keyed, under 15 g

        assertThat(service.calibrateUser(USER)).isNull();

        verify(cgmRepo, never()).findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(any(), anyLong());
        assertThat(scalesGiven).isEmpty();
        verify(foodRepo).deleteByUserId(USER);
        verify(foodRepo, never()).save(any());
        verify(foods).invalidate(USER);
    }

    private void note(long epochMs, double carbs, List<FoodShare> shares) {
        Note n = new Note();
        n.setTimestamp(wall(epochMs));
        n.setCarbs(carbs);
        n.setInsulin(4.0);
        notes.add(n);
        sharesByNote.put(n, shares);
    }

    @Test
    void batchCountsUsersWithAFitAndSurvivesAFailingUser() {
        switchesOn();
        cleanMeals("7", TRUTH_7, 2, 120);
        UUID broken = UUID.randomUUID();
        UUID empty = UUID.randomUUID();
        List<User> users = List.of(user(broken), user(USER), user(empty));
        when(userRepo.findByEmailNotLike("azt1d-subject-%@dataset.local")).thenReturn(users);
        when(settings.getUserSettings(broken)).thenThrow(new IllegalStateException("boom"));
        when(noteRepo.findByUserIdAndTimestampBetween(eq(empty), any(), any())).thenReturn(List.of());

        assertThat(service.calibrateAllRealUsers()).isEqualTo(1);
        verify(foodRepo).deleteByUserId(empty);
    }

    private static User user(UUID id) {
        User u = mock(User.class);
        when(u.getId()).thenReturn(id);
        return u;
    }
}
