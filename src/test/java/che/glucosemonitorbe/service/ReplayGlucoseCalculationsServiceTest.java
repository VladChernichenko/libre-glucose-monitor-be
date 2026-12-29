package che.glucosemonitorbe.service;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.coefficients.ReplayInput;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.LibreUpstreamStatusDTO;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.TestWindowRatios;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.learning.PredictionUncertaintyModel;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickSeverity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GlucoseCalculationsService#replayPath}: a past forecast recomputed with given settings. The
 * models are real and the repositories answer by range, so data that must not be seen is really there.
 */
class ReplayGlucoseCalculationsServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final String NAME = "replay_user";
    /** The user's zone, away from UTC so mixing wall time with epoch time shows. */
    private static final ZoneOffset ZONE = ZoneOffset.ofHours(4);
    private static final Instant INSTANT = Instant.parse("2026-12-20T08:30:00Z");
    private static final LocalDateTime AT = LocalDateTime.ofInstant(INSTANT, ZONE);

    private final NoteRepository noteRepository = mock(NoteRepository.class);
    private final CgmReadingRepository readingRepository = mock(CgmReadingRepository.class);
    private final LibreLinkUpSyncService libre = mock(LibreLinkUpSyncService.class);
    private final UserService userService = mock(UserService.class);
    private final UserSettingsService userSettingsService = mock(UserSettingsService.class);
    private final UserInsulinPreferencesService insulinPrefs = mock(UserInsulinPreferencesService.class);
    private final DigitalTwinService twin = mock(DigitalTwinService.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final List<Note> notes = new ArrayList<>();
    private final List<CgmReading> cgmRows = new ArrayList<>();

    private CgmFreshnessService cgm;
    private GlucoseCalculationsService service;

    @BeforeEach
    void setUp() {
        toggles.setHovorkaModelEnabled(true);
        toggles.setNutritionAwarePredictionEnabled(true);
        toggles.setActivityLoggingEnabled(true);
        toggles.setExerciseLatePhaseEnabled(true);
        toggles.setEmpiricalTwinEnabled(true);
        toggles.setEmpiricalTrendCarryEnabled(true);

        when(noteRepository.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenAnswer(i -> {
            LocalDateTime from = i.getArgument(1);
            LocalDateTime to = i.getArgument(2);
            return notes.stream().filter(n -> !n.getTimestamp().isBefore(from) && !n.getTimestamp().isAfter(to))
                    .sorted(Comparator.comparing(Note::getTimestamp).reversed()).toList();
        });
        when(readingRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(USER), anyLong(), anyLong()))
                .thenAnswer(i -> cgmRows.stream()
                        .filter(r -> r.getDateTimestamp() >= i.<Long>getArgument(1)
                                && r.getDateTimestamp() <= i.<Long>getArgument(2))
                        .sorted(Comparator.comparing(CgmReading::getDateTimestamp)).toList());
        when(readingRepository.findFirstByUserIdOrderByDateTimestampDesc(USER)).thenAnswer(i ->
                cgmRows.stream().max(Comparator.comparing(CgmReading::getDateTimestamp)));
        when(libre.upstreamStatus(USER)).thenReturn(new LibreUpstreamStatusDTO(true, "CLOSED", null));
        when(twin.activeScales(any())).thenReturn(Optional.empty());
        when(twin.activeUncertainty(any())).thenReturn(PredictionUncertaintyModel.populationDefault());
        when(userService.getUserByUsername(NAME)).thenReturn(UserDto.builder().id(USER).username(NAME).build());
        when(userSettingsService.getUserSettings(USER)).thenReturn(settings(10.0));
        RapidInsulinIobParameters rapid = new RapidInsulinIobParameters(4.5, 55.0);
        when(insulinPrefs.getRapidIobParameters(USER)).thenReturn(rapid);
        when(insulinPrefs.rapidCurveByCode(USER)).thenReturn(code -> rapid);
        when(insulinPrefs.getLongActingDurationHours(USER)).thenReturn(42.0);

        ObjectMapper mapper = new ObjectMapper();
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService hovorka = new HovorkaGlucosePredictionService(
                new HovorkaParameterService(userSettingsService, twin, toggles), new HovorkaOdeSolver(gut),
                new BasalInsulinResolver(), insulinPrefs, gut, userSettingsService, new DigitalTwinResidualProvider(twin));
        hovorka.setGammaAbsorptionEnabled(true);
        cgm = spy(new CgmFreshnessService(readingRepository, libre));
        service = new GlucoseCalculationsService(new CarbsOnBoardService(userSettingsService),
                new InsulinCalculatorService(userSettingsService), noteRepository, userService, insulinPrefs,
                mapper, toggles, userSettingsService, new NoteToCarbsEntryMapper(toggles, mapper));
        ReflectionTestUtils.setField(service, "hovorkaService", hovorka);
        ReflectionTestUtils.setField(service, "cgmFreshnessService", cgm);

        history(AT, INSTANT);
    }

    /** A meal with its bolus, a walk, a basal dose and a rising CGM, all before the forecast moment. */
    private void history(LocalDateTime at, Instant instant) {
        notes.clear();
        cgmRows.clear();
        note(at, 60.0, 5.0, Note.TYPE_NORMAL, instant);
        note(at.minusMinutes(150), 30.0, 2.0, Note.TYPE_NORMAL, instant.minus(150, ChronoUnit.MINUTES));
        note(at.minusHours(20), 0.0, 18.0, Note.TYPE_LONG_ACTING, instant.minus(20, ChronoUnit.HOURS));
        activity(at.minusHours(10), instant.minus(10, ChronoUnit.HOURS));
        for (int m = 60; m >= 0; m -= 5) reading(instant.minus(m, ChronoUnit.MINUTES), 144 - m / 2);
    }

    private Note note(LocalDateTime at, double carbs, double insulin, String type, Instant loggedAt) {
        Note n = new Note(USER, at, carbs, insulin, "Lunch");
        n.setId(UUID.randomUUID());
        n.setType(type);
        // created_at is written on the JVM clock
        n.setCreatedAt(LocalDateTime.ofInstant(loggedAt, ZoneId.systemDefault()));
        notes.add(n);
        return n;
    }

    private void activity(LocalDateTime at, Instant loggedAt) {
        Note n = note(at, 0.0, 0.0, Note.TYPE_ACTIVITY, loggedAt);
        n.setIntensity("MODERATE");
        n.setDurationMin(60);
    }

    private void reading(Instant at, int sgv) {
        cgmRows.add(CgmReading.builder().userId(USER).sgv(sgv).dateTimestamp(at.toEpochMilli()).build());
    }

    private static UserSettingsDTO settings(double gramsPerUnit) {
        return TestWindowRatios.setAll(new UserSettingsDTO(null, USER, 2.0, 45, 240), gramsPerUnit);
    }

    private static UserSettingsDTO with(PredictionEngine engine, UserSettingsDTO s) {
        s.setPredictionEngine(engine);
        return s;
    }

    private static ReplayInput input(UserSettingsDTO settings) {
        return new ReplayInput(USER, NAME, AT, INSTANT, 8.0, settings);
    }

    private static List<Double> values(List<PredictionPointDTO> path) {
        return path.stream().map(PredictionPointDTO::getPredictedGlucose).toList();
    }

    private static double atMinute(List<PredictionPointDTO> path, int minute) {
        return path.stream().filter(p -> Duration.between(AT, p.getTimestamp()).toMinutes() == minute)
                .findFirst().orElseThrow().getPredictedGlucose();
    }

    @ParameterizedTest
    @EnumSource(value = PredictionEngine.class, names = {"HOVORKA", "EMPIRICAL"})
    void replayUsesGivenSettingsNotStoredOnes(PredictionEngine engine) {
        List<PredictionPointDTO> eight = service.replayPath(input(with(engine, settings(8.0))));
        List<PredictionPointDTO> twelve = service.replayPath(input(with(engine, settings(12.0))));

        // The same grams are worth more units at 8 g/U, so they push glucose higher.
        assertThat(atMinute(eight, 120)).isGreaterThan(atMinute(twelve, 120) + 0.5);
        verify(userSettingsService, never()).getUserSettings(any());
    }

    @Test
    void replayTakesTheBaseIsfFromTheGivenSettingsToo() {
        UserSettingsDTO given = settings(10.0);
        List<Double> before = values(service.replayPath(input(given)));
        // Stored base ISF and weight differ; neither may reach a replay.
        UserSettingsDTO stored = settings(10.0);
        stored.setAllWindowIsf(0.8);
        stored.setBodyWeightKg(120.0);
        when(userSettingsService.getUserSettings(USER)).thenReturn(stored);

        assertThat(values(service.replayPath(input(given)))).isEqualTo(before);
        UserSettingsDTO weaker = settings(10.0);
        weaker.setAllWindowIsf(1.0);
        assertThat(values(service.replayPath(input(weaker)))).isNotEqualTo(before);
    }

    @Test
    void replayEngineComesFromTheGivenSettings() {
        when(userSettingsService.getUserSettings(USER)).thenReturn(with(PredictionEngine.HOVORKA, settings(10.0)));

        List<PredictionPointDTO> path = service.replayPath(input(with(PredictionEngine.EMPIRICAL, settings(10.0))));

        assertThat(path).allSatisfy(p -> assertThat(p.getAbsorptionMode()).isEqualTo("EMPIRICAL_TWIN"));
    }

    @ParameterizedTest
    @EnumSource(PredictionEngine.class)
    void replayNeverReadsCurrentTrend(PredictionEngine engine) {
        service.replayPath(input(with(engine, settings(10.0))));

        verify(cgm, never()).freshTrendMmolPerMin(any(), any());
        verify(cgm, never()).freshRecentTrendMmolPerMin(any(), any());
        verify(cgm, never()).freshReading(any(), any());
        verify(cgm, never()).recentLowMmol(any(), any(), any());
        verify(cgm, atLeastOnce()).trendAt(USER, INSTANT);
        verify(cgm, atLeastOnce()).recentTrendAt(USER, INSTANT);
    }

    @ParameterizedTest
    @EnumSource(PredictionEngine.class)
    void replayNeverQueriesNotesAfterAt(PredictionEngine engine) {
        service.replayPath(input(with(engine, settings(10.0))));

        ArgumentCaptor<LocalDateTime> until = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(noteRepository, atLeastOnce()).findByUserIdAndTimestampBetween(eq(USER), any(), until.capture());
        assertThat(until.getAllValues()).allSatisfy(t -> assertThat(t).isBeforeOrEqualTo(AT));
        assertThat(mockingDetails(noteRepository).getInvocations())
                .allSatisfy(i -> assertThat(i.getMethod().getName()).isEqualTo("findByUserIdAndTimestampBetween"));
    }

    /** The leak test: everything that happened or was entered later changes nothing. */
    @ParameterizedTest
    @EnumSource(value = PredictionEngine.class, names = {"HOVORKA", "EMPIRICAL"})
    void replayIsUnchangedByAnythingThatAppearedLater(PredictionEngine engine) {
        UserSettingsDTO s = with(engine, settings(10.0));
        List<Double> before = values(service.replayPath(input(s)));

        note(AT.plusMinutes(1), 90.0, 0.0, Note.TYPE_NORMAL, INSTANT.plusSeconds(60));
        note(AT.plusMinutes(30), 0.0, 9.0, Note.TYPE_NORMAL, INSTANT.plusSeconds(1800));
        note(AT.plusHours(1), 0.0, 40.0, Note.TYPE_LONG_ACTING, INSTANT.plusSeconds(3600));
        activity(AT.plusMinutes(10), INSTANT.plusSeconds(600));
        // Timed before the forecast but entered an hour after it: the forecast could not know them.
        Instant entered = INSTANT.plusSeconds(3600);
        note(AT.minusMinutes(20), 90.0, 0.0, Note.TYPE_NORMAL, entered);
        note(AT.minusHours(30), 0.0, 40.0, Note.TYPE_LONG_ACTING, entered);
        activity(AT.minusMinutes(30), entered);
        for (int m = 1; m <= 240; m += 5) reading(INSTANT.plus(m, ChronoUnit.MINUTES), 300);
        UserSettingsDTO sickLater = s.withSickProfile(new SickProfile(List.of(new SickProfile.Span(
                AT.plusMinutes(5), null, AT.plusMinutes(5), SickSeverity.SEVERE)), 30.0));

        assertThat(values(service.replayPath(input(sickLater)))).isEqualTo(before);
    }

    @Test
    void anIllnessThatBeganLaterDoesNotReachTheFallbackModelEither() {
        toggles.setHovorkaModelEnabled(false);
        UserSettingsDTO s = settings(10.0);
        List<Double> before = values(service.replayPath(input(s)));

        assertThat(values(service.replayPath(input(s.withSickProfile(new SickProfile(List.of(new SickProfile.Span(
                AT.plusMinutes(5), null, AT.plusMinutes(5), SickSeverity.SEVERE)), 30.0)))))).isEqualTo(before);
    }

    /** Hibernate stamps created_at at insert, just after the snapshot's own moment was taken. */
    @Test
    void theNoteTheSnapshotWasMadeForIsSeen() {
        List<Double> before = values(service.replayPath(input(settings(10.0))));
        Note anchor = notes.get(0);
        anchor.setCreatedAt(anchor.getCreatedAt().plusSeconds(3));
        assertThat(values(service.replayPath(input(settings(10.0))))).isEqualTo(before);

        notes.remove(anchor);
        assertThat(values(service.replayPath(input(settings(10.0))))).isNotEqualTo(before);
    }

    @Test
    void replayUsesTheCgmTrendAtThatInstant() {
        List<Double> rising = values(service.replayPath(input(settings(10.0))));
        cgmRows.clear();
        for (int m = 60; m >= 0; m -= 5) reading(INSTANT.minus(m, ChronoUnit.MINUTES), 144 + m);

        assertThat(values(service.replayPath(input(settings(10.0)))).get(5)).isLessThan(rising.get(5));
    }

    @ParameterizedTest
    @EnumSource(PredictionEngine.class)
    void replayOfThisMomentEqualsTheLiveForecast(PredictionEngine engine) {
        Instant now = Instant.now();
        LocalDateTime wall = LocalDateTime.ofInstant(now, ZONE);
        history(wall, now);
        UserSettingsDTO s = with(engine, settings(10.0));
        when(userSettingsService.getUserSettings(USER)).thenReturn(s);

        List<PredictionPointDTO> live = service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .userId(NAME).currentGlucose(8.0)
                .clientTimeInfo(ClientTimeInfo.builder().timestamp(wall.toString()).build()).build()).getPredictionPath();

        assertThat(service.replayPath(new ReplayInput(USER, NAME, wall, now, 8.0, s))).isEqualTo(live);
    }

    @Test
    void replayIsAlwaysFourHoursLong() {
        // A dual-wave meal stretches the live path to 8 h.
        notes.get(0).setNutritionProfile("{\"suggestedDurationHours\": 8.0}");

        List<PredictionPointDTO> path = service.replayPath(input(settings(10.0)));

        assertThat(path).hasSize(48);
        assertThat(path.get(47).getTimestamp()).isEqualTo(AT.plusMinutes(240));
        assertThat(atMinute(path, 60)).isPositive();
    }

    @Test
    void replayWritesNothing() {
        UserSettingsDTO s = settings(10.0);
        s.setTimezone("Asia/Dubai");
        SickProfile profile = s.getSickProfile();

        service.replayPath(input(s));

        verify(userSettingsService, never()).recordClientZone(any(), any(), any());
        verify(noteRepository, never()).save(any());
        verify(readingRepository, never()).save(any());
        assertThat(mockingDetails(userSettingsService).getInvocations()).isEmpty();
        assertThat(s.getSickProfile()).isSameAs(profile);
    }

    private void applyTwin(double isfScale, double agScale, double egpScale) {
        when(twin.activeScales(any())).thenReturn(Optional.of(new TwinScales(isfScale, agScale, 1.0, egpScale)));
    }

    private void enableTwinProposals() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
    }

    private List<Double> live() {
        return values(service.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .userId(NAME).currentGlucose(8.0)
                .clientTimeInfo(ClientTimeInfo.builder().timestamp(AT.toString()).build()).build()).getPredictionPath());
    }

    /** The proposed coefficients already carry the twin's ISF and carb scales: neither side gets them twice. */
    @Test
    void replayIgnoresTwinIsfAndAgScales() {
        enableTwinProposals();
        UserSettingsDTO s = settings(10.0);
        applyTwin(1.0, 1.0, 1.0);
        List<Double> neutral = values(service.replayPath(input(s)));
        applyTwin(1.0, 1.0, 1.3);
        List<Double> egpOnly = values(service.replayPath(input(s)));
        // The basal-production scale has no counterpart in the coefficients, so it stays.
        assertThat(egpOnly).isNotEqualTo(neutral);

        applyTwin(1.4, 1.0, 1.3);
        assertThat(values(service.replayPath(input(s)))).isEqualTo(egpOnly);
        applyTwin(1.0, 0.7, 1.3);
        assertThat(values(service.replayPath(input(s)))).isEqualTo(egpOnly);
        applyTwin(1.4, 0.7, 1.3);
        assertThat(values(service.replayPath(input(s)))).isEqualTo(egpOnly);
    }

    @Test
    void theLiveForecastKeepsTheTwinScales() {
        enableTwinProposals();
        when(userSettingsService.getUserSettings(USER)).thenReturn(settings(10.0));
        applyTwin(1.0, 1.0, 1.0);
        List<Double> neutral = live();

        applyTwin(1.4, 1.0, 1.0);
        assertThat(live()).isNotEqualTo(neutral);
        applyTwin(1.0, 0.7, 1.0);
        assertThat(live()).isNotEqualTo(neutral);
    }

    @Test
    void withProposalsOffTheReplayKeepsTheTwinScales() {
        applyTwin(1.0, 1.0, 1.0);
        List<Double> neutral = values(service.replayPath(input(settings(10.0))));

        applyTwin(1.4, 1.0, 1.0);
        assertThat(values(service.replayPath(input(settings(10.0))))).isNotEqualTo(neutral);
        applyTwin(1.0, 0.7, 1.0);
        assertThat(values(service.replayPath(input(settings(10.0))))).isNotEqualTo(neutral);
    }

    /** Without the instant the shared calculation would run live, on today's trend and all notes. */
    @Test
    void aReplayWithoutItsInstantIsRefused() {
        assertThatThrownBy(() -> new ReplayInput(USER, NAME, AT, null, 8.0, settings(10.0)))
                .isInstanceOf(NullPointerException.class);
    }

    /** Going on without the trend in one of two compared runs would look like a settings effect. */
    @ParameterizedTest
    @EnumSource(PredictionEngine.class)
    void aFailedTrendLookupFailsTheReplay(PredictionEngine engine) {
        doThrow(new DataAccessResourceFailureException("down")).when(cgm).trendAt(any(), any());
        assertThatThrownBy(() -> service.replayPath(input(with(engine, settings(10.0)))))
                .isInstanceOf(DataAccessResourceFailureException.class);

        doReturn(OptionalDouble.of(0.05)).when(cgm).trendAt(any(), any());
        doThrow(new DataAccessResourceFailureException("down")).when(cgm).recentTrendAt(any(), any());
        assertThatThrownBy(() -> service.replayPath(input(with(engine, settings(10.0)))))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }
}
