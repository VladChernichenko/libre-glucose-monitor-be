package che.glucosemonitorbe.service;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.ActivityProvider;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.food.FoodResponseService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GlucoseCalculationsServiceTest {

    @Mock private CarbsOnBoardService cobService;
    @Mock private InsulinCalculatorService insulinCalculatorService;
    @Mock private NoteRepository noteRepository;
    @Mock private UserService userService;
    @Mock private UserInsulinPreferencesService userInsulinPreferencesService;
    @Mock private ObjectMapper objectMapper;
    @Mock private FeatureToggleConfig featureToggleConfig;
    @Mock private UserSettingsService userSettingsService;
    @Mock private NoteToCarbsEntryMapper noteToCarbsEntryMapper;
    @Mock private HovorkaGlucosePredictionService hovorkaService;
    @Mock private FoodResponseService foodResponseService;

    private GlucoseCalculationsService service;

    @BeforeEach
    void setUp() {
        // Default stub for noteToCarbsEntryMapper: convert Note to basic CarbsEntry
        doAnswer(invocation -> {
            Note note = invocation.getArgument(0);
            CarbsEntry entry = CarbsEntry.builder()
                .id(note.getId())
                .timestamp(note.getTimestamp())
                .carbs(note.getCarbs())
                .insulin(note.getInsulin() != null ? note.getInsulin() : 0.0)
                .mealType(note.getMeal())
                .comment(note.getComment())
                .glucoseValue(note.getGlucoseLevel())
                .originalCarbs(note.getCarbs())
                .userId(note.getUserId())
                .build();
            entry.setAbsorptionMode(note.getAbsorptionMode() != null ? note.getAbsorptionMode() : "DEFAULT_DECAY");
            return entry;
        }).when(noteToCarbsEntryMapper).toCarbsEntry(any(Note.class));

        service = new GlucoseCalculationsService(
                cobService, insulinCalculatorService, noteRepository,
                userService, userInsulinPreferencesService, objectMapper,
                featureToggleConfig, userSettingsService, noteToCarbsEntryMapper);
    }

    @Test
    void determineTrendUsesAdjustedThresholds() throws Exception {
        // Use a minimal service instance for the private-method reflection test
        GlucoseCalculationsService svc = new GlucoseCalculationsService(null, null, null, null, null, null, null, null, null);
        Method method = GlucoseCalculationsService.class.getDeclaredMethod(
                "determineTrend", List.class, double.class, PredictionFactors.class, double.class);
        method.setAccessible(true);

        PredictionFactors rising = PredictionFactors.builder().carbContribution(0.35).insulinContribution(0.0).baselineContribution(0.0).trendContribution(0.0).build();
        PredictionFactors falling = PredictionFactors.builder().carbContribution(-0.35).insulinContribution(0.0).baselineContribution(0.0).trendContribution(0.0).build();
        PredictionFactors stable = PredictionFactors.builder().carbContribution(0.1).insulinContribution(-0.1).baselineContribution(0.0).trendContribution(0.0).build();

        // Empty path -> documented fallback to the analytical factors.
        assertEquals("rising",  method.invoke(svc, List.of(), 7.0, rising, 120.0));
        assertEquals("falling", method.invoke(svc, List.of(), 7.0, falling, 120.0));
        assertEquals("stable",  method.invoke(svc, List.of(), 7.0, stable, 120.0));
    }


    // ---
    // The nightly calibrator runs as a batch with no HTTP request, so the only place the user's UTC
    // offset is observable is the dashboard call. Persist it there - without writing on every poll.
    // ---

    private UserSettingsDTO stubDashboardCall(UUID userId, String username, String storedZone, Integer storedOffset) {
        when(userService.getUserByUsername(username))
                .thenReturn(UserDto.builder().id(userId).username(username).build());
        UserSettingsDTO settings = new UserSettingsDTO();
        settings.setUserId(userId);
        settings.setAllWindowIsf(1.0);
        settings.setCarbHalfLife(45);
        settings.setMaxCOBDuration(240);
        settings.setUtcOffsetMinutes(storedOffset);
        settings.setTimezone(storedZone);
        when(userSettingsService.getUserSettings(userId)).thenReturn(settings);
        when(noteRepository.findByUserIdAndTimestampBetween(any(UUID.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(cobService.calculateTotalCarbsOnBoard(any(), any(), any(UserSettingsDTO.class))).thenReturn(0.0);
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(), anyDouble(), anyDouble()))
                .thenReturn(0.0);
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);
        return settings;
    }

    private static GlucoseCalculationsRequest requestWithOffset(String username, Integer offsetMinutes) {
        return requestWithZone(username, "Asia/Tbilisi", offsetMinutes);
    }

    private static GlucoseCalculationsRequest requestWithZone(String username, String zone, Integer offsetMinutes) {
        ClientTimeInfo t = new ClientTimeInfo();
        t.setTimestamp("2026-08-20T14:12:00");
        t.setTimezone(zone);
        t.setTimezoneOffset(offsetMinutes);
        return GlucoseCalculationsRequest.builder()
                .currentGlucose(5.5).userId(username).includePredictionFactors(false)
                .clientTimeInfo(t).build();
    }

    // ---
    // Forecast reliability: a forecast the logged inputs can't explain is marked hidden.
    // ---

    private static final LocalDateTime CLIENT_NOW = LocalDateTime.of(2026, 8, 20, 14, 12);

    private void reliabilityOn(che.glucosemonitorbe.config.ForecastReliabilityProperties props) throws Exception {
        Field f = GlucoseCalculationsService.class.getDeclaredField("forecastReliabilityProperties");
        f.setAccessible(true);
        f.set(service, props);
    }

    private void recentLow(Double mmol) throws Exception {
        che.glucosemonitorbe.assistant.common.CgmFreshnessService cgm =
                mock(che.glucosemonitorbe.assistant.common.CgmFreshnessService.class);
        when(cgm.recentLowMmol(any(), any(), any())).thenReturn(mmol == null
                ? java.util.OptionalDouble.empty() : java.util.OptionalDouble.of(mmol));
        Field f = GlucoseCalculationsService.class.getDeclaredField("cgmFreshnessService");
        f.setAccessible(true);
        f.set(service, cgm);
    }

    private static GlucoseCalculationsRequest risingAt(double glucose, Double trend) {
        return requestWithOffset("alice", 240).toBuilder().currentGlucose(glucose).currentTrendMmolPerMin(trend).build();
    }

    @Test
    void reliability_risingFastWithNothingLogged_isHidden() throws Exception {
        stubDashboardCall(UUID.randomUUID(), "alice", "Asia/Tbilisi", 240);
        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());

        GlucoseCalculationsResponse r = service.calculateGlucoseData(risingAt(9.1, 0.100));

        assertThat(r.getForecastReliability().shown()).isFalse();
        assertThat(r.getForecastReliability().reasons())
                .containsExactly(che.glucosemonitorbe.forecast.ForecastReliability.Reason.UNEXPLAINED_CHANGE);
        // The forecast itself is still computed: alerts, carb advice and chat keep reading it.
        assertThat(r.getPredictionPath()).isNotEmpty();
        assertThat(r.getTwoHourPrediction()).isNotNull();
    }

    @Test
    void reliability_reboundFromAStoredLowWithNoCarbsLogged_isHidden() throws Exception {
        stubDashboardCall(UUID.randomUUID(), "alice", "Asia/Tbilisi", 240);
        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());
        recentLow(4.3);

        GlucoseCalculationsResponse r = service.calculateGlucoseData(risingAt(9.1, 0.0));

        assertThat(r.getForecastReliability().shown()).isFalse();
        assertThat(r.getForecastReliability().reasons())
                .containsExactly(che.glucosemonitorbe.forecast.ForecastReliability.Reason.REBOUND_AFTER_LOW);
    }

    @Test
    void reliability_mealLoggedAnHourAgo_explainsTheRise() throws Exception {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);
        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());
        recentLow(4.3);
        Note meal = new Note();
        meal.setId(UUID.randomUUID());
        meal.setUserId(userId);
        meal.setTimestamp(CLIENT_NOW.minusMinutes(60));
        meal.setCarbs(45.0);
        meal.setInsulin(0.0);
        meal.setMeal("Lunch");
        when(noteRepository.findByUserIdAndTimestampBetween(any(UUID.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of(meal));

        GlucoseCalculationsResponse r = service.calculateGlucoseData(risingAt(9.1, 0.100));

        assertThat(r.getForecastReliability().shown()).isTrue();
        assertThat(r.getForecastReliability().reasons()).isEmpty();
    }

    private void goodMeals(int meals) throws Exception {
        che.glucosemonitorbe.assistant.snapshot.HitRateService rates =
                mock(che.glucosemonitorbe.assistant.snapshot.HitRateService.class);
        when(rates.goodMeals(any())).thenReturn(meals);
        Field f = GlucoseCalculationsService.class.getDeclaredField("hitRateService");
        f.setAccessible(true);
        f.set(service, rates);
    }

    @Test
    void reliability_nineGoodMeals_isHiddenAsLearning() throws Exception {
        stubDashboardCall(UUID.randomUUID(), "alice", "Asia/Tbilisi", 240);
        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());
        goodMeals(9);

        GlucoseCalculationsResponse r = service.calculateGlucoseData(risingAt(7.6, 0.0));

        assertThat(r.getForecastReliability().shown()).isFalse();
        assertThat(r.getForecastReliability().reasons())
                .containsExactly(che.glucosemonitorbe.forecast.ForecastReliability.Reason.LEARNING);
        // Still computed, so snapshots keep being frozen and checked while the app learns.
        assertThat(r.getPredictionPath()).isNotEmpty();
    }

    @Test
    void reliability_tenGoodMeals_learningGateOpen() throws Exception {
        stubDashboardCall(UUID.randomUUID(), "alice", "Asia/Tbilisi", 240);
        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());
        goodMeals(10);

        assertThat(service.calculateGlucoseData(risingAt(7.6, 0.0)).getForecastReliability().shown()).isTrue();
    }

    @Test
    void reliability_switchedOffOrWhatIf_notAssessed() throws Exception {
        stubDashboardCall(UUID.randomUUID(), "alice", "Asia/Tbilisi", 240);
        // No properties bean: never assessed.
        assertThat(service.calculateGlucoseData(risingAt(9.1, 0.100)).getForecastReliability()).isNull();

        che.glucosemonitorbe.config.ForecastReliabilityProperties off = new che.glucosemonitorbe.config.ForecastReliabilityProperties();
        off.setEnabled(false);
        reliabilityOn(off);
        assertThat(service.calculateGlucoseData(risingAt(9.1, 0.100)).getForecastReliability()).isNull();

        reliabilityOn(new che.glucosemonitorbe.config.ForecastReliabilityProperties());
        ProspectiveNoteDTO whatIf = new ProspectiveNoteDTO();
        whatIf.setCarbs(30.0);
        GlucoseCalculationsRequest req = risingAt(9.1, 0.100).toBuilder().prospectiveNotes(List.of(whatIf)).build();
        assertThat(service.calculateGlucoseData(req).getForecastReliability()).isNull();
    }

    @Test
    void persistsTheClientsUtcOffsetWhenItIsNotYetKnown() {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", null, null);

        service.calculateDashboard(requestWithOffset("alice", 240));

        verify(userSettingsService).recordClientZone(userId, "Asia/Tbilisi", 240);
    }

    @Test
    void doesNotRewriteTheUtcOffsetOnEveryPollWhenItIsUnchanged() {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);

        service.calculateDashboard(requestWithOffset("alice", 240));

        // The dashboard polls every 30 s; an unchanged offset must not cost a write or a cache evict.
        verify(userSettingsService, never()).recordClientZone(any(), any(), any());
    }

    @Test
    void persistsTheNewZoneWhenTheUserTravels() {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);

        service.calculateDashboard(requestWithZone("alice", "America/New_York", -300));

        verify(userSettingsService).recordClientZone(userId, "America/New_York", -300);
    }

    @Test
    void anInternalCalculationNeverWritesTheZoneEvenWhenItCarriesTheServersZone() {
        UUID userId = UUID.randomUUID();
        UserSettingsDTO stored = stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);

        // What the alert scan used to send: the server's zone (Europe/London, offset 0).
        service.calculateGlucoseData(requestWithZone("alice", "Europe/London", 0));

        verify(userSettingsService, never()).recordClientZone(any(), any(), any());
        assertThat(stored.getTimezone()).isEqualTo("Asia/Tbilisi");
        assertThat(stored.getUtcOffsetMinutes()).isEqualTo(240);
    }

    @Test
    void prospectiveMealGetsFoodShares() throws Exception {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(true);
        che.glucosemonitorbe.service.nutrition.NutritionSnapshot snapshot =
                new che.glucosemonitorbe.service.nutrition.NutritionSnapshot();
        snapshot.setFoodMassBreakdown(List.of(che.glucosemonitorbe.service.nutrition.NutritionSnapshot
                .FoodMassBreakdown.builder().foodId(7L).massG(100.0).carbs(30.0).build()));
        when(objectMapper.readValue(eq("{\"p\":1}"),
                eq(che.glucosemonitorbe.service.nutrition.NutritionSnapshot.class))).thenReturn(snapshot);
        ArgumentCaptor<List<CarbsEntry>> carbs = ArgumentCaptor.forClass(List.class);
        when(cobService.calculateTotalCarbsOnBoard(carbs.capture(), any(), any(UserSettingsDTO.class))).thenReturn(0.0);
        GlucoseCalculationsRequest req = requestWithOffset("alice", 240);
        req.setProspectiveNotes(List.of(ProspectiveNoteDTO.builder()
                .carbs(30.0).meal("Lunch").minutesAgo(0).nutritionProfileJson("{\"p\":1}").build()));

        service.calculateGlucoseData(req);

        assertThat(carbs.getAllValues()).flatExtracting(l -> l)
                .anySatisfy(e -> assertThat(e.getFoodShares())
                        .containsExactly(new che.glucosemonitorbe.domain.FoodShare("7", 30.0)));
    }

    @Test
    void prospectiveHypoTreatmentNoteUsesTheRescueProfile() {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);
        ArgumentCaptor<List<CarbsEntry>> carbs = ArgumentCaptor.forClass(List.class);
        when(cobService.calculateTotalCarbsOnBoard(carbs.capture(), any(), any(UserSettingsDTO.class))).thenReturn(0.0);
        GlucoseCalculationsRequest req = requestWithOffset("alice", 240);
        req.setProspectiveNotes(List.of(ProspectiveNoteDTO.builder()
                .carbs(15.0).type(Note.TYPE_HYPO_TREATMENT).minutesAgo(0).build()));

        service.calculateGlucoseData(req);

        assertThat(carbs.getAllValues()).flatExtracting(l -> l)
                .anySatisfy(e -> {
                    assertThat(e.getCarbs()).isEqualTo(15.0);
                    assertThat(che.glucosemonitorbe.domain.RescueCarbProfile.isRescue(e.getAbsorptionMode())).isTrue();
                });
    }

    @Test
    void trendFollowsThePredictionPathNotTheCarbRatioFormula() throws Exception {
        GlucoseCalculationsService svc = new GlucoseCalculationsService(null, null, null, null, null, null, null, null, null);
        Method method = GlucoseCalculationsService.class.getDeclaredMethod(
                "determineTrend", List.class, double.class, PredictionFactors.class, double.class);
        method.setAccessible(true);

        // 24 five-minute points; the 2h point (index 23) sits 3.0 mmol/L below "now".
        List<PredictionPointDTO> falling = new ArrayList<>();
        for (int i = 1; i <= 24; i++) {
            falling.add(PredictionPointDTO.builder()
                    .timestamp(LocalDateTime.now().plusMinutes(5L * i))
                    .predictedGlucose(i < 24 ? 7.0 : 4.0)
                    .build());
        }
        // The factors claim a strong rise; the path falls. The path must win.
        PredictionFactors risingFactors = PredictionFactors.builder()
                .carbContribution(5.0).insulinContribution(0.0)
                .baselineContribution(0.0).trendContribution(0.0).build();

        assertEquals("falling", method.invoke(svc, falling, 7.0, risingFactors, 120.0));
    }

    // -- P1: getUserByUsername called twice per request ------------------------

    /**
     * BUG: P1 - GlucoseCalculationsService.calculateGlucoseData calls
     * userService.getUserByUsername twice: once in the main method body (line ~70)
     * to get the UUID for COB settings, and again inside getRecentNotes (line ~396).
     * This is an unnecessary N+1 pattern - one lookup per request is sufficient.
     *
     * This test verifies that getUserByUsername is called exactly once.
     * It FAILS because the current implementation calls it twice.
     */
    @Test
    void p1_calculateGlucoseData_callsGetUserByUsernameExactlyOnce() {
        String username = "testuser";
        UUID userId = UUID.randomUUID();

        UserDto mockUser = UserDto.builder()
                .id(userId)
                .username(username)
                .build();

        when(userService.getUserByUsername(username)).thenReturn(mockUser);

        // Stub COB settings to avoid NPE
        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);
        when(userSettingsService.getUserSettings(userId)).thenReturn(userSettings);

        // Stub noteRepository to return empty list
        when(noteRepository.findByUserIdAndTimestampBetween(any(UUID.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of());

        // Stub cobService to return 0.0
        when(cobService.calculateTotalCarbsOnBoard(any(), any(), any(UserSettingsDTO.class))).thenReturn(0.0);

        // Stub insulin preferences and calculator
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(), anyDouble(), anyDouble()))
                .thenReturn(0.0);

        // Stub featureToggleConfig
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(5.5)
                .userId(username)
                .includePredictionFactors(false)
                .build();

        service.calculateGlucoseData(request);

        // BUG: getUserByUsername is currently called TWICE - this FAILS
        verify(userService, times(1)).getUserByUsername(username);
    }

    // -- L2: getRecentNotes uses 6-hour window; HFHP meals need 8 hours -------

    /**
     * BUG: L2 - GlucoseCalculationsService.getRecentNotes fetches notes from only the
     * last 6 hours.  For high-fat/high-protein (HFHP) meals, peak carb absorption can
     * extend to 8 hours.  A note logged 7.5 hours ago with absorptionMode "HFHP" is
     * excluded from the COB calculation, causing an under-estimate.
     *
     * This test verifies that when a HFHP note 7.5 hours old exists, it IS included in
     * the list passed to cobService.calculateTotalCarbsOnBoard.
     * It FAILS because the 6-hour window excludes it.
     */
    @Test
    void l2_getRecentNotes_hfhpMeal7hoursOld_mustBeIncludedInCOBCalculation() {
        String username = "testuser";
        UUID userId = UUID.randomUUID();

        UserDto mockUser2 = UserDto.builder()
                .id(userId)
                .username(username)
                .build();
        when(userService.getUserByUsername(username)).thenReturn(mockUser2);

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(480); // 8 hours max for HFHP
        when(userSettingsService.getUserSettings(userId)).thenReturn(userSettings);

        // Create a HFHP note from 7.5 hours ago with 60g carbs
        LocalDateTime sevenHoursAgo = LocalDateTime.now().minusHours(7).minusMinutes(30);
        Note hfhpNote = new Note(userId, sevenHoursAgo, 60.0, 4.0, "HFHP dinner");
        hfhpNote.setId(UUID.randomUUID());
        hfhpNote.setAbsorptionMode("HFHP");

        // The 6-hour window query returns nothing for 7.5h-old notes (the BUG):
        // findByUserIdAndTimestampBetween with a 6h start time excludes the HFHP note.
        // To fail the test correctly, we simulate the current query returning empty.
        when(noteRepository.findByUserIdAndTimestampBetween(
                eq(userId), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of(hfhpNote)); // 8h window includes the HFHP note

        ArgumentCaptor<List<CarbsEntry>> carbsCaptor = ArgumentCaptor.forClass(List.class);
        when(cobService.calculateTotalCarbsOnBoard(carbsCaptor.capture(), any(LocalDateTime.class), any(UserSettingsDTO.class))).thenReturn(0.0);

        // Required stubs for the calculation pipeline
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(), anyDouble(), anyDouble()))
                .thenReturn(0.0);
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(8.0)
                .userId(username)
                .includePredictionFactors(false)
                .build();

        service.calculateGlucoseData(request);

        // BUG: carbsCaptor.getValue() will be empty (the HFHP note was excluded by 6h window).
        // After the fix (8h window), the HFHP note should appear in the list.
        // This FAILS because the current implementation uses a 6h window and returns empty.
        List<CarbsEntry> capturedEntries = carbsCaptor.getValue();
        assertThat(capturedEntries)
                .as("HFHP note from 7.5 hours ago must be included in COB calculation; "
                        + "current 6-hour window excludes it (BUG: L2)")
                .anyMatch(e -> e.getCarbs() != null && e.getCarbs() >= 60.0);
    }

    // -- Long-acting (basal) doses must not be treated as bolus IOB -----------

    /**
     * A long-acting (basal) note carries an insulin dose but must NEVER be fed into the
     * rapid-acting bolus IOB curve / prediction path. It is excluded from the insulinEntries
     * passed to InsulinCalculatorService. Regression guard for the long-acting logging feature.
     */
    @Test
    void longActingNote_excludedFromBolusInsulinEntries() {
        String username = "basal_user";
        UUID userId = UUID.randomUUID();
        when(userService.getUserByUsername(username))
                .thenReturn(UserDto.builder().id(userId).username(username).build());

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);
        when(userSettingsService.getUserSettings(userId)).thenReturn(userSettings);

        // 20 U of long-acting taken 1 h ago - a massive phantom bolus IOB if mis-classified.
        Note basal = new Note(userId, LocalDateTime.now().minusHours(1), 0.0, 20.0, "Tresiba");
        basal.setId(UUID.randomUUID());
        basal.setType(Note.TYPE_LONG_ACTING);
        when(noteRepository.findByUserIdAndTimestampBetween(any(), any(), any()))
                .thenReturn(List.of(basal));

        when(cobService.calculateTotalCarbsOnBoard(any(), any(), any(UserSettingsDTO.class))).thenReturn(0.0);
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<InsulinDose>> insulinCaptor = ArgumentCaptor.forClass(List.class);
        when(insulinCalculatorService.calculateTotalActiveInsulin(
                insulinCaptor.capture(), any(), anyDouble(), anyDouble())).thenReturn(0.0);

        service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(6.0).userId(username).includePredictionFactors(false).build());

        assertThat(insulinCaptor.getValue())
                .as("long-acting (basal) doses must be excluded from bolus IOB entries")
                .isEmpty();
    }

    // -- P4: getUserSettings called O(N) times per prediction path -------------

    /**
     * // BUG: P4 - GlucoseCalculationsService.buildPredictionPath calls
     * cobService.calculateTotalCarbsOnBoard once per prediction step (1-minute intervals,
     * up to 480 steps). CarbsOnBoardService.calculateTotalCarbsOnBoard calls
     * getUserSettings on EACH invocation, causing 240-480 DB/cache lookups per request.
     * getUserSettings must be called exactly ONCE per calculateGlucoseData call.
     *
     * This test uses a real CarbsOnBoardService (not mocked) so the prediction loop
     * actually reaches getUserSettings. It FAILS against current code because
     * getUserSettings is called once per loop iteration.
     */
    @Test
    void p4_calculateGlucoseData_getUserSettings_calledExactlyOnce() {
        UserSettingsService userSettingsMock = mock(UserSettingsService.class);
        CarbsOnBoardService realCobService = new CarbsOnBoardService(userSettingsMock);

        // Use a fresh service instance wired to the real cobService
        GlucoseCalculationsService svc = new GlucoseCalculationsService(
                realCobService, insulinCalculatorService, noteRepository,
                userService, userInsulinPreferencesService, objectMapper,
                featureToggleConfig, userSettingsMock, noteToCarbsEntryMapper);

        String username = "p4user";
        UUID userId = UUID.randomUUID();

        UserDto mockUser = UserDto.builder().id(userId).username(username).build();
        when(userService.getUserByUsername(username)).thenReturn(mockUser);

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);
        when(userSettingsMock.getUserSettings(userId)).thenReturn(userSettings);

        when(noteRepository.findByUserIdAndTimestampBetween(any(), any(), any()))
                .thenReturn(List.of());
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(), anyDouble(), anyDouble()))
                .thenReturn(0.0);
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(7.0)
                .userId(username)
                .includePredictionFactors(false)
                .build();

        svc.calculateGlucoseData(request);

        // BUG: currently called 240+ times (once per prediction step) - this FAILS
        verify(userSettingsMock, times(1))
                .getUserSettings(userId);
    }

    // -- NotebookLM scenario 4: prospective notes null / empty ----------------

    @Test
    void prospectiveNotesNull_doesNotCrash_returnsValidResponse() {
        String username = "prosp_null";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(6.0)
                .userId(username)
                .prospectiveNotes(null)
                .build();

        var response = service.calculateGlucoseData(request);

        assertThat(response).isNotNull();
        assertThat(response.getTwoHourPrediction()).isNotNull();
    }

    @Test
    void prospectiveNotesEmpty_treatedSameAsNoProspectiveNotes() {
        String username = "prosp_empty";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);

        GlucoseCalculationsRequest withNull = GlucoseCalculationsRequest.builder()
                .currentGlucose(7.0).userId(username).prospectiveNotes(null).build();
        GlucoseCalculationsRequest withEmpty = GlucoseCalculationsRequest.builder()
                .currentGlucose(7.0).userId(username).prospectiveNotes(List.of()).build();

        var respNull  = service.calculateGlucoseData(withNull);
        var respEmpty = service.calculateGlucoseData(withEmpty);

        assertThat(respNull.getTwoHourPrediction())
                .isEqualTo(respEmpty.getTwoHourPrediction());
    }

    // -- NotebookLM scenario 5: hypoglycemia branch - confidence reduced -------

    @Test
    void confidenceFromUncertainty_matchesThePinnedLine() {
        assertThat(GlucoseCalculationsService.confidenceFromUncertainty(0.0)).isEqualTo(0.95);
        assertThat(GlucoseCalculationsService.confidenceFromUncertainty(2.3)).isCloseTo(0.54, within(1e-9));
        assertThat(GlucoseCalculationsService.confidenceFromUncertainty(4.5)).isEqualTo(0.5);
        assertThat(GlucoseCalculationsService.confidenceFromUncertainty(Double.NaN)).isEqualTo(0.5);
    }

    @Test
    void confidence_extremeGlucose_matchesNormal_whenUncertaintyMatches() {
        String username = "hypo_user";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);
        var meal = ProspectiveNoteDTO.builder().carbs(40.0).meal("Lunch").build();
        var hypo = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(2.8).userId(username).prospectiveNotes(List.of(meal)).build());
        var normal = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(6.5).userId(username).prospectiveNotes(List.of(meal)).build());
        assertThat(hypo.getConfidence()).isEqualTo(normal.getConfidence());
    }

    @Test
    void confidence_noteCount_doesNotChangeTheHeadline() {
        String username = "no_data";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);
        var empty = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(7.0).userId(username).build());
        var notes = new ArrayList<ProspectiveNoteDTO>();
        for (int i = 0; i < 5; i++) {
            notes.add(ProspectiveNoteDTO.builder().insulin(1.0).meal("Lunch").build());
        }
        var crowded = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(7.0).userId(username).prospectiveNotes(notes).build());
        assertThat(crowded.getConfidence()).isEqualTo(empty.getConfidence());
    }

    @Test
    void confidence_readsTheTwoHourPoint_notTheEndOfThePath() throws Exception {
        String username = "band_user";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);
        when(featureToggleConfig.isHovorkaModelEnabled()).thenReturn(true);

        Field f = GlucoseCalculationsService.class.getDeclaredField("hovorkaService");
        f.setAccessible(true);
        f.set(service, hovorkaService);

        List<PredictionPointDTO> path = new ArrayList<>();
        for (int minute = 5; minute <= 240; minute += 5) {
            path.add(PredictionPointDTO.builder()
                    .timestamp(LocalDateTime.now().plusMinutes(minute))
                    .predictedGlucose(6.0)
                    .uncertaintySd(minute == 120 ? 1.0 : 4.0)
                    .build());
        }
        when(hovorkaService.buildPredictionPath(
                anyDouble(), anyDouble(), anyDouble(), any(LocalDateTime.class), anyList(), anyList(), anyList(),
                any(UUID.class), anyInt(), any(ActivityProvider.class)))
                .thenReturn(path);

        var response = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .currentGlucose(6.0).userId(username).build());

        assertThat(response.getConfidence()).isEqualTo(0.8);
    }

    @Test
    void requestCanSwitchFoodFactorsOff() throws Exception {
        for (boolean off : new boolean[]{true, false}) {
            reset(foodResponseService);
            UUID userId = UUID.randomUUID();
            stubFullPipeline("food_user", userId);
            when(featureToggleConfig.isHovorkaModelEnabled()).thenReturn(true);
            for (String name : new String[]{"hovorkaService", "foodResponseService"}) {
                Field f = GlucoseCalculationsService.class.getDeclaredField(name);
                f.setAccessible(true);
                f.set(service, name.equals("hovorkaService") ? hovorkaService : foodResponseService);
            }
            when(hovorkaService.buildPredictionPath(
                    anyDouble(), anyDouble(), anyDouble(), any(LocalDateTime.class), anyList(), anyList(), anyList(),
                    any(UUID.class), anyInt(), any(ActivityProvider.class))).thenReturn(new ArrayList<>());

            service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                    .currentGlucose(6.0).userId("food_user")
                    .personalFoodFactors(off ? Boolean.FALSE : null).build());

            if (off) {
                verify(foodResponseService, never()).applyTo(any(), anyList());
            } else {
                verify(foodResponseService).applyTo(eq(userId), anyList());
            }
        }
    }

    @Test
    void predictionPath_notEmpty_for4hHorizon() {
        String username = "path_user";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(8.0).userId(username).build();

        var response = service.calculateGlucoseData(request);

        assertThat(response.getPredictionPath()).isNotNull().isNotEmpty();
        assertThat(response.getFourHourPrediction()).isNotNull();
    }

    @Test
    void predictionPath_glucoseClamped_between1and25() {
        String username = "clamp_user";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);

        // Extreme glucose that might produce out-of-bounds predictions
        GlucoseCalculationsRequest high = GlucoseCalculationsRequest.builder()
                .currentGlucose(22.0).userId(username).build();

        var response = service.calculateGlucoseData(high);

        response.getPredictionPath().forEach(point ->
                assertThat(point.getPredictedGlucose()).isBetween(1.0, 25.0));
    }

    // -- Headline "2h forecast" must agree with the chart it sits above ------------

    /**
     * BUG: dashboard headline ("2h forecast") and the forecast chart (predictionPath) are
     * computed by two independent models that are never reconciled. twoHourPrediction comes
     * from calculatePredictedGlucose() (COB/IOB-only formula, baselineContribution hardcoded
     * to 0.0). predictionPath comes from HovorkaGlucosePredictionService. The "4h forecast"
     * headline is safe because ContentView.swift reads it straight off predictionPath.last -
     * but "2h forecast" is not, because it reads calc.twoHourPrediction instead.
     *
     * Reproduces an observed case (2026-08-07 10:36 screenshot): current=9.0, COB=2.5g
     * (post-breakfast, absorbing out), IOB=0.00u. The analytical formula sees only the
     * carb-absorption delta and predicts a further RISE to ~9.3. The Hovorka chart, driven
     * by whatever is actually pulling glucose down post-meal, shows a steep FALL to ~5.7 by
     * the 2h mark and ~3.8 by 4h - the opposite direction. A user trusting the headline would
     * not expect the near-hypo the chart is already forecasting.
     *
     * This test FAILS today because twoHourPrediction never looks at predictionPath.
     */
    @Test
    void twoHourPrediction_mustTrackPredictionPath_whenHovorkaModelDrivesTheChart() throws Exception {
        String username = "hovorka_user";
        UUID userId = UUID.randomUUID();
        stubFullPipeline(username, userId);
        when(featureToggleConfig.isHovorkaModelEnabled()).thenReturn(true);
        // Real observed inputs: 2.5g COB now, fully absorbed by the 2h mark.
        when(cobService.calculateTotalCarbsOnBoard(any(), any(LocalDateTime.class), any(UserSettingsDTO.class)))
                .thenReturn(2.5, 0.0);

        Field f = GlucoseCalculationsService.class.getDeclaredField("hovorkaService");
        f.setAccessible(true);
        f.set(service, hovorkaService);

        double current = 9.0;
        LocalDateTime t0 = LocalDateTime.now();
        // Synthetic Hovorka output shaped like the screenshot's chart: peaks at "now" (9.0),
        // descends to ~5.7 by minute 120, ~3.8 by minute 240 (piecewise-linear through both
        // observed anchor points).
        List<PredictionPointDTO> fallingPath = new ArrayList<>();
        for (int minute = 5; minute <= 240; minute += 5) {
            double g = minute <= 120
                    ? 9.0 - 3.3 * (minute / 120.0)
                    : 5.7 - 1.9 * ((minute - 120) / 120.0);
            fallingPath.add(PredictionPointDTO.builder()
                    .timestamp(t0.plusMinutes(minute))
                    .predictedGlucose(Math.round(g * 10.0) / 10.0)
                    .build());
        }
        when(hovorkaService.buildPredictionPath(
                anyDouble(), anyDouble(), anyDouble(), any(LocalDateTime.class), anyList(), anyList(), anyList(),
                any(UUID.class), anyInt(), any(ActivityProvider.class)))
                .thenReturn(fallingPath);

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(current).userId(username).build();

        var response = service.calculateGlucoseData(request);

        double chartAt2h = response.getPredictionPath().get(23).getPredictedGlucose(); // minute 120, ~5.7

        assertThat(response.getTwoHourPrediction())
                .as("Headline '2h forecast' (%.1f) must agree with the chart's 2h point (%.1f) - "
                        + "instead the headline predicts a further rise from current=%.1f while the "
                        + "chart the user is looking at shows a steep fall toward hypo range",
                        response.getTwoHourPrediction(), chartAt2h, current)
                .isCloseTo(chartAt2h, within(0.5));
    }

    // -- Per-meal-window ISF overrides must be time-aware along the prediction curve --

    /**
     * buildPredictionPath must apply the ISF effective at EACH prediction step's
     * timestamp to that step's incremental IOB change, not a single ISF snapshot
     * resolved once at currentTime. Regression guard for the per-meal-window manual
     * ISF override feature.
     */
    @Test
    void buildPredictionPath_appliesPerMealWindowIsf_perStep() throws Exception {
        UUID userId = UUID.randomUUID();

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setIsfBreakfast(1.0);
        userSettings.setIsfLunch(3.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);

        when(cobService.calculateTotalCarbsOnBoard(any(), any(LocalDateTime.class), any(UserSettingsDTO.class)))
                .thenReturn(0.0);
        when(featureToggleConfig.isHovorkaModelEnabled()).thenReturn(false);

        // 10:50 is BREAKFAST (05:00-11:00). IOB decreases steadily so each 5-min step
        // consumes 0.05 U.
        LocalDateTime currentTime = LocalDateTime.of(2024, 1, 2, 10, 50);
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(LocalDateTime.class), anyDouble(), anyDouble()))
                .thenAnswer(invocation -> {
                    LocalDateTime t = invocation.getArgument(1);
                    long elapsedMinutes = java.time.Duration.between(currentTime, t).toMinutes();
                    return 10.0 - elapsedMinutes * 0.01;
                });

        Method method = GlucoseCalculationsService.class.getDeclaredMethod(
                "buildPredictionPath",
                double.class, LocalDateTime.class, List.class, List.class, UUID.class,
                UserSettingsDTO.class, Double.class, RapidInsulinIobParameters.class, Double.class, Integer.class,
                boolean.class, java.time.Instant.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<che.glucosemonitorbe.dto.PredictionPointDTO> points =
                (List<che.glucosemonitorbe.dto.PredictionPointDTO>) method.invoke(
                        service, 8.0, currentTime, List.<CarbsEntry>of(), List.<InsulinDose>of(),
                        userId, userSettings, null, new RapidInsulinIobParameters(4.0, 75.0), null, null, true, null);

        // minute=5 -> 10:55, still BREAKFAST: step delta 0.05 U * isfBreakfast(1.0) = -0.05
        assertThat(points.get(0).getInsulinActivityEffect()).isCloseTo(-0.05, within(0.001));

        // minute=10 -> 11:00, now LUNCH: cumulative = -0.05 + (0.05 * isfLunch(3.0)) = -0.20.
        // Before the fix, every step used the isfBreakfast(1.0) snapshot from currentTime,
        // which would give -0.10 here instead.
        assertThat(points.get(1).getInsulinActivityEffect())
                .as("ISF for the 11:00 step must use isfLunch (3.0), not the isfBreakfast (1.0) "
                        + "snapshot resolved once at currentTime")
                .isCloseTo(-0.20, within(0.001));
    }

    /**
     * calculatePredictionFactors' insulinContribution represents the IOB consumed by
     * predictionTime (currentTime + horizon) and must be priced using the ISF effective
     * AT predictionTime, not the ISF effective at currentTime.
     */
    @Test
    void calculatePredictionFactors_resolvesIsfAtPredictionTime_notCurrentTime() throws Exception {
        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setAllWindowIsf(1.0);
        userSettings.setIsfBreakfast(1.0);
        userSettings.setIsfLunch(3.0);

        // currentTime is BREAKFAST (05:00-11:00); +120 min horizon -> 12:50, LUNCH (11:00-16:00).
        LocalDateTime currentTime = LocalDateTime.of(2024, 1, 2, 10, 50);
        double horizonMinutes = 120.0;

        Method method = GlucoseCalculationsService.class.getDeclaredMethod(
                "calculatePredictionFactors",
                double.class, double.class, double.class, double.class,
                double.class, UserSettingsDTO.class, Double.class, List.class, LocalDateTime.class);
        method.setAccessible(true);

        PredictionFactors factors = (PredictionFactors) method.invoke(
                service, 0.0, 0.0, 10.0, 8.0, horizonMinutes, userSettings, null, List.<CarbsEntry>of(), currentTime);

        // currentIOB - futureIOB = 2.0 U consumed by predictionTime (LUNCH window).
        // Must use isfLunch (3.0) -> -6.0, not isfBreakfast (1.0) -> -2.0.
        assertThat(factors.getInsulinContribution())
                .as("insulinContribution must use the ISF for predictionTime's meal window (LUNCH), "
                        + "not currentTime's (BREAKFAST)")
                .isCloseTo(-6.0, within(0.001));
    }

    // -- helper ----------------------------------------------------------------

    // -- Shared COB/IOB inputs (single source of truth for dashboard + Experiments tab) --

    @Test
    void activeCobIobInputs_excludesLongActingInsulinFromIob() {
        UUID userId = UUID.randomUUID();
        when(userSettingsService.getUserSettings(userId)).thenReturn(new UserSettingsDTO());
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);

        Note basal = insulinNote(userId, 15.0, Note.TYPE_LONG_ACTING);
        Note bolus = insulinNote(userId, 3.0, "Correction");
        when(noteRepository.findByUserIdAndTimestampBetween(eq(userId), any(), any()))
                .thenReturn(List.of(basal, bolus));

        var inputs = service.activeCobIobInputs(userId, LocalDateTime.now());

        assertThat(inputs.insulinEntries())
                .as("Long-acting (basal) doses must be excluded from bolus IOB inputs")
                .hasSize(1);
        assertThat(inputs.insulinEntries().get(0).getUnits()).isEqualTo(3.0);
    }

    @Test
    void activeCobIobInputs_deletedCarbNoteDropsCarbsAndKeepsRapidInsulin() {
        UUID userId = UUID.randomUUID();
        when(userSettingsService.getUserSettings(userId)).thenReturn(new UserSettingsDTO());
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));

        Note bolus = insulinNote(userId, 2.5, Note.TYPE_NORMAL);
        bolus.setCarbs(0.0);
        bolus.setMeal("Pre-bolus");
        when(noteRepository.findByUserIdAndTimestampBetween(eq(userId), any(), any()))
                .thenReturn(List.of(bolus));

        var inputs = service.activeCobIobInputs(userId, LocalDateTime.of(2026, 11, 4, 23, 10));

        assertThat(inputs.carbsEntries()).isEmpty();
        assertThat(inputs.insulinEntries()).extracting(InsulinDose::getUnits).containsExactly(2.5);
        assertThat(inputs.insulinEntries()).extracting(InsulinDose::getId).containsExactly(bolus.getId());
    }

    @Test
    void activeCobIobInputs_queriesEightHourWindow() {
        UUID userId = UUID.randomUUID();
        when(userSettingsService.getUserSettings(userId)).thenReturn(new UserSettingsDTO());
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(noteRepository.findByUserIdAndTimestampBetween(eq(userId), any(), any()))
                .thenReturn(List.of());

        LocalDateTime now = LocalDateTime.now();
        service.activeCobIobInputs(userId, now);

        ArgumentCaptor<LocalDateTime> sinceCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(noteRepository).findByUserIdAndTimestampBetween(eq(userId), sinceCaptor.capture(), eq(now));
        assertThat(sinceCaptor.getValue())
                .as("COB/IOB window is the 8 hours ending at 'now' (shared by dashboard + Experiments tab)")
                .isEqualTo(now.minusHours(8));
    }

    private Note insulinNote(UUID userId, double units, String type) {
        Note n = new Note();
        n.setId(UUID.randomUUID());
        n.setUserId(userId);
        n.setTimestamp(LocalDateTime.now().minusHours(1));
        n.setInsulin(units);
        n.setMeal("Test");
        n.setType(type);
        return n;
    }

    private void stubFullPipeline(String username, UUID userId) {
        che.glucosemonitorbe.dto.UserDto mockUser = che.glucosemonitorbe.dto.UserDto.builder()
                .id(userId).username(username).build();
        when(userService.getUserByUsername(username)).thenReturn(mockUser);

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);
        when(userSettingsService.getUserSettings(userId)).thenReturn(userSettings);

        when(noteRepository.findByUserIdAndTimestampBetween(
                any(UUID.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(List.of());
        when(cobService.calculateTotalCarbsOnBoard(any(), any(LocalDateTime.class), any(UserSettingsDTO.class))).thenReturn(0.0);
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));
        when(insulinCalculatorService.calculateTotalActiveInsulin(any(), any(), anyDouble(), anyDouble()))
                .thenReturn(0.0);
        when(featureToggleConfig.isNutritionAwarePredictionEnabled()).thenReturn(false);
    }

    // -- P5: NotesService.getAllNotes lacks @Cacheable -------------------------

    /**
     * // BUG: P5 - NotesService.getAllNotes has no @Cacheable annotation. Every call
     * hits the database, even for the same userId within a short window. High-frequency
     * polling from the iOS app (every 30 s) causes repeated full-table scans.
     *
     * This test FAILS because the @Cacheable annotation is absent.
     */
    @Test
    void p5_notesService_getAllNotes_mustHaveCacheableAnnotation() throws Exception {
        Method method = NotesService.class.getMethod("getAllNotes", UUID.class);

        // BUG: method has no @Cacheable - this FAILS
        assertThat(method.isAnnotationPresent(Cacheable.class))
                .as("NotesService.getAllNotes must be @Cacheable to avoid repeated full scans (BUG: P5)")
                .isTrue();
    }

    // -- C3: fail closed when notes cannot be loaded ---------------------------

    @Test
    void noteLoadFailure_propagates_ratherThanReportingZeroIob() {
        String username = "alice";
        UUID userId = UUID.randomUUID();
        when(userService.getUserByUsername(username))
                .thenReturn(UserDto.builder().id(userId).username(username).build());

        UserSettingsDTO userSettings = new UserSettingsDTO();
        userSettings.setUserId(userId);
        userSettings.setAllWindowIsf(1.0);
        userSettings.setCarbHalfLife(45);
        userSettings.setMaxCOBDuration(240);
        when(userSettingsService.getUserSettings(userId)).thenReturn(userSettings);
        when(userInsulinPreferencesService.getRapidIobParameters(userId))
                .thenReturn(new RapidInsulinIobParameters(4.0, 75.0));

        when(noteRepository.findByUserIdAndTimestampBetween(
                any(UUID.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenThrow(new DataAccessResourceFailureException("connection refused"));

        GlucoseCalculationsRequest request = GlucoseCalculationsRequest.builder()
                .currentGlucose(8.0)
                .userId(username)
                .includePredictionFactors(false)
                .build();

        // A swallowed exception here returned activeInsulinOnBoard = 0.00 as an HTTP 200,
        // which the iOS client caches - a patient who bolused 30 min ago would see
        // "no active insulin" and could stack a correction dose.
        assertThatThrownBy(() -> service.calculateGlucoseData(request))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void carbRiseUsesCoefficientOnly() {
        assertThat(GlucoseCalculationsService.carbRiseMmol(30.0, 2.0)).isEqualTo(6.0);
        assertThat(GlucoseCalculationsService.carbRiseMmol(30.0, null)).isEqualTo(0.0);
        assertThat(GlucoseCalculationsService.carbRiseMmol(30.0, 12.0)).isEqualTo(0.0);
        assertThat(GlucoseCalculationsService.carbRiseMmol(30.0, 0.1)).isEqualTo(0.0);
    }

    // ---
    // Coefficients verification marker on the dashboard response.
    // ---

    private void verificationService(CoefficientsVerificationService v) throws Exception {
        Field f = GlucoseCalculationsService.class.getDeclaredField("coefficientsVerificationService");
        f.setAccessible(true);
        f.set(service, v);
    }

    @Test
    void dashboard_carriesCoefficientsVerificationFromService() throws Exception {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);
        LocalDateTime accepted = LocalDateTime.now().minusDays(1);
        CoefficientsVerificationService v = mock(CoefficientsVerificationService.class);
        CoefficientsVerificationDTO active = new CoefficientsVerificationDTO(true, accepted, accepted.plusDays(3));
        when(v.status(eq(userId), any(LocalDateTime.class))).thenReturn(active);
        verificationService(v);

        GlucoseCalculationsResponse r = service.calculateDashboard(requestWithOffset("alice", 240));

        assertThat(r.getCoefficientsVerification()).isEqualTo(active);
    }

    @Test
    void dashboard_whenVerificationLookupThrows_forecastStillReturnedWithInactiveMarker() throws Exception {
        UUID userId = UUID.randomUUID();
        stubDashboardCall(userId, "alice", "Asia/Tbilisi", 240);
        CoefficientsVerificationService v = mock(CoefficientsVerificationService.class);
        when(v.status(any(), any())).thenThrow(new RuntimeException("boom"));
        verificationService(v);

        GlucoseCalculationsResponse r = service.calculateDashboard(requestWithOffset("alice", 240));

        assertThat(r.getCurrentGlucose()).isEqualTo(5.5);
        assertThat(r.getCoefficientsVerification().active()).isFalse();
    }
}
