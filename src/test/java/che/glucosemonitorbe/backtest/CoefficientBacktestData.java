package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshot;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotRepository;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotService;
import che.glucosemonitorbe.assistant.snapshot.SnapshotForecaster;
import che.glucosemonitorbe.coefficients.CoefficientVerificationEvaluator;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.InsulinCatalog;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.UserInsulinPreferences;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.HypoEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserInsulinCurveRepository;
import che.glucosemonitorbe.repository.UserInsulinPreferencesRepository;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.InsulinCatalogService;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One account of a local database, read into memory, with the production services of a forecast
 * replay wired over it. Repositories are mocks answering from the loaded rows, so nothing can be
 * written. Feature flags are those of {@code application.yml} and the environment.
 */
final class CoefficientBacktestData {

    final UUID userId;
    final String username;
    UserSettingsDTO settings;
    private LocalDateTime settingsUpdatedAt;
    /** All of the account's snapshots, excluded ones included, oldest first. */
    final List<ForecastSnapshot> snapshots = new ArrayList<>();
    final Map<UUID, Note> notes = new LinkedHashMap<>();
    final List<CgmReading> cgm = new ArrayList<>();
    private final List<String> notModelled = new ArrayList<>();
    GlucoseCalculationsService calculations;
    private ForecastSnapshotService snapshotService;
    private CgmFreshnessService freshness;
    /** When each reading (by its epoch-ms) was stored, and each snapshot's model version. */
    private final Map<Long, Instant> readingStoredAt = new LinkedHashMap<>();
    private final Map<UUID, String> modelVersions = new LinkedHashMap<>();
    private final List<Instant> noteDeletions = new ArrayList<>();
    UserSettingsService settingsService;
    final NoteRepository noteRepository = mock(NoteRepository.class);
    CgmReadingRepository readings;
    FeatureToggleConfig toggles;
    UserInsulinPreferencesService prefs;

    private CoefficientBacktestData(UUID userId, String username) {
        this.userId = userId;
        this.username = username;
    }

    /** Username to id of the accounts that have snapshots, most snapshots first; {@code only} limits it. */
    static Map<String, UUID> accounts(Connection c, String only) throws Exception {
        Map<String, UUID> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("select u.username, u.id from users u join forecast_snapshot f"
                + " on f.user_id=u.id group by u.id, u.username order by count(*) desc");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (only == null || only.equals(rs.getString(1))) out.put(rs.getString(1), (UUID) rs.getObject(2));
            }
        }
        return out;
    }

    static CoefficientBacktestData load(Connection c, UUID userId, String username) throws Exception {
        CoefficientBacktestData d = new CoefficientBacktestData(userId, username);
        d.loadSettings(c);
        d.loadNotes(c);
        d.loadCgm(c);
        d.loadSnapshots(c);
        d.loadNoteDeletions(c);
        d.checkNotModelled(c);
        d.wire(c);
        return d;
    }

    List<ForecastSnapshot> includedSnapshots() {
        return snapshots.stream().filter(s -> !s.isExcluded()).toList();
    }

    /**
     * True when the settings row and every note timed in the 56 h before {@code at} are unchanged since
     * the snapshot was made (within the replay's slack). Deleted notes leave no trace.
     */
    boolean inputsUntouched(ForecastSnapshot s, LocalDateTime at) {
        LocalDateTime since = knownUntil(s.getMadeAt());
        if (settingsUpdatedAt != null && settingsUpdatedAt.isAfter(since)) return false;
        return notesBefore(at).noneMatch(n -> n.getUpdatedAt() != null && n.getUpdatedAt().isAfter(since));
    }

    CgmFreshnessService freshness() {
        return freshness;
    }

    String modelVersion(ForecastSnapshot s) {
        return modelVersions.get(s.getId());
    }

    /** Runs {@code work} seeing only the CGM readings stored by {@code instant}. */
    <T> T withCgmStoredBy(Instant instant, Supplier<T> work) {
        List<CgmReading> all = new ArrayList<>(cgm);
        cgm.removeIf(r -> readingStoredAt.get(r.getDateTimestamp()).isAfter(instant));
        try {
            return work.get();
        } finally {
            cgm.clear();
            cgm.addAll(all);
        }
    }

    /**
     * Runs a live calculation as of {@code instant}: without the notes entered later, with the given
     * settings as the stored ones and {@code asOf} as the CGM source.
     */
    <T> T withLive(Instant instant, UserSettingsDTO then, CgmFreshnessService asOf, Supplier<T> work) {
        Map<UUID, Note> all = new LinkedHashMap<>(notes);
        LocalDateTime knownUntil = knownUntil(instant);
        notes.values().removeIf(n -> n.getCreatedAt() != null && n.getCreatedAt().isAfter(knownUntil));
        when(settingsService.getUserSettings(any())).thenReturn(then);
        ReflectionTestUtils.setField(calculations, "cgmFreshnessService", asOf);
        try {
            return work.get();
        } finally {
            notes.clear();
            notes.putAll(all);
            when(settingsService.getUserSettings(any())).thenReturn(settings);
            ReflectionTestUtils.setField(calculations, "cgmFreshnessService", freshness);
        }
    }

    boolean notesEditedAfter(ForecastSnapshot s, LocalDateTime at) {
        LocalDateTime since = knownUntil(s.getMadeAt());
        return notesBefore(at).anyMatch(n -> n.getUpdatedAt() != null && n.getUpdatedAt().isAfter(since)
                && !n.getCreatedAt().isAfter(since));
    }

    boolean notesAddedAfter(ForecastSnapshot s, LocalDateTime at) {
        LocalDateTime since = knownUntil(s.getMadeAt());
        return notesBefore(at).anyMatch(n -> n.getCreatedAt() != null && n.getCreatedAt().isAfter(since));
    }

    /** Whether the chat records a note deletion in the {@code window} after the freeze. */
    boolean noteDeletedWithin(ForecastSnapshot s, Duration window) {
        return noteDeletions.stream()
                .anyMatch(d -> d.isAfter(s.getMadeAt()) && !d.isAfter(s.getMadeAt().plus(window)));
    }

    private static LocalDateTime knownUntil(Instant instant) {
        return LocalDateTime.ofInstant(instant.plus(GlucoseCalculationsService.REPLAY_CREATED_AT_SLACK),
                ZoneId.systemDefault());
    }

    private Stream<Note> notesBefore(LocalDateTime at) {
        LocalDateTime from = at.minusHours(BasalInsulinResolver.LOOKBACK_HOURS);
        return notes.values().stream()
                .filter(n -> !n.getTimestamp().isBefore(from) && !n.getTimestamp().isAfter(at));
    }

    Note note(UUID id) {
        return notes.get(id);
    }

    LocalDateTime wallTime(ForecastSnapshot s) {
        return snapshotService.wallTime(userId, s.getMadeAt());
    }

    /** State the app applies to forecasts that this replay leaves out; empty when there is none. */
    List<String> notModelled() {
        return notModelled;
    }

    /** The real evaluator over the loaded rows: no hypos, and the record is "written" without a database. */
    CoefficientVerificationEvaluator evaluator() {
        CoefficientVerificationRepository repository = mock(CoefficientVerificationRepository.class);
        when(repository.updateIfRunning(any())).thenReturn(1);
        ForecastSnapshotRepository snapshotRepository = mock(ForecastSnapshotRepository.class);
        when(snapshotRepository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(userId), any()))
                .thenAnswer(inv -> includedSnapshots().stream()
                        .filter(s -> !s.getMadeAt().isBefore(inv.getArgument(1))).toList());
        return new CoefficientVerificationEvaluator(repository, mock(HypoEventRepository.class), snapshotRepository,
                snapshotService, noteRepository, calculations, settingsService, users());
    }

    private UserService users() {
        UserService users = mock(UserService.class);
        UserDto user = UserDto.builder().id(userId).username(username).build();
        when(users.getUserByUsername(username)).thenReturn(user);
        User entity = new User();
        entity.setUsername(username);
        when(users.getUserById(userId)).thenReturn(entity);
        return users;
    }

    private void wire(Connection c) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new FileSystemResource("src/main/resources/application.yml"))
                .forEach(env.getPropertySources()::addLast);
        toggles = Binder.get(env).bind("app.features", FeatureToggleConfig.class).get();

        settingsService = mock(UserSettingsService.class);
        when(settingsService.getUserSettings(any())).thenReturn(settings);
        prefs = insulinPreferences(c, toggles);

        noteRepository(noteRepository);
        readings = mock(CgmReadingRepository.class);
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(userId), anyLong(), anyLong()))
                .thenAnswer(inv -> between(inv.getArgument(1), inv.getArgument(2)));

        DallaManGutModel gut = new DallaManGutModel();
        // No account may have an applied digital twin here (checked in checkNotModelled): the mock is neutral.
        HovorkaGlucosePredictionService hovorka = new HovorkaGlucosePredictionService(
                new HovorkaParameterService(settingsService, mock(DigitalTwinService.class), toggles),
                new HovorkaOdeSolver(gut), new BasalInsulinResolver(), prefs, gut, settingsService,
                PredictionResidualProvider.NONE);
        hovorka.setGammaAbsorptionEnabled(toggles.isGammaAbsorptionEnabled());

        ObjectMapper json = new ObjectMapper();
        calculations = new GlucoseCalculationsService(mock(CarbsOnBoardService.class),
                mock(InsulinCalculatorService.class), noteRepository, users(), prefs, json, toggles, settingsService,
                new NoteToCarbsEntryMapper(toggles, json));
        ReflectionTestUtils.setField(calculations, "hovorkaService", hovorka);
        freshness = new CgmFreshnessService(readings, mock(LibreLinkUpSyncService.class));
        ReflectionTestUtils.setField(calculations, "cgmFreshnessService", freshness);
        snapshotService = new ForecastSnapshotService(mock(ForecastSnapshotRepository.class), noteRepository,
                mock(SnapshotForecaster.class), settingsService, json);
    }

    private void noteRepository(NoteRepository repository) {
        when(repository.findByUserIdAndTimestampBetween(eq(userId), any(), any())).thenAnswer(inv -> {
            LocalDateTime from = inv.getArgument(1), to = inv.getArgument(2);
            return notes.values().stream()
                    .filter(n -> !n.getTimestamp().isBefore(from) && !n.getTimestamp().isAfter(to)).toList();
        });
        when(repository.findByIdAndUserId(any(), eq(userId)))
                .thenAnswer(inv -> Optional.ofNullable(notes.get(inv.<UUID>getArgument(0))));
    }

    /** {@code cgm} is ordered by time, so the window is found by binary search. */
    private List<CgmReading> between(long from, long to) {
        int low = 0, high = cgm.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (cgm.get(mid).getDateTimestamp() < from) low = mid + 1;
            else high = mid;
        }
        int end = low;
        while (end < cgm.size() && cgm.get(end).getDateTimestamp() <= to) end++;
        return cgm.subList(low, end);
    }

    private UserInsulinPreferencesService insulinPreferences(Connection c, FeatureToggleConfig toggles)
            throws Exception {
        Map<String, InsulinCatalog> catalog = new LinkedHashMap<>();
        Map<UUID, InsulinCatalog> byId = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("select * from insulin_catalog");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                InsulinCatalog i = InsulinCatalog.builder().id((UUID) rs.getObject("id")).code(rs.getString("code"))
                        .category(InsulinCatalog.Category.valueOf(rs.getString("category")))
                        .peakMinutes(rs.getObject("peak_minutes") == null ? null : rs.getInt("peak_minutes"))
                        .diaHours(dbl(rs, "dia_hours")).build();
                catalog.put(i.getCode(), i);
                byId.put(i.getId(), i);
            }
        }
        InsulinCatalogService catalogService = mock(InsulinCatalogService.class);
        when(catalogService.findByCode(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(catalog.get(inv.<String>getArgument(0))));
        when(catalogService.getRequiredByCode(anyString()))
                .thenAnswer(inv -> Objects.requireNonNull(catalog.get(inv.<String>getArgument(0))));
        UserInsulinPreferencesRepository repository = mock(UserInsulinPreferencesRepository.class);
        try (PreparedStatement ps = c.prepareStatement("select * from user_insulin_preferences where user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                when(repository.findByUserId(userId)).thenReturn(Optional.of(UserInsulinPreferences.builder()
                        .userId(userId).rapidInsulin(byId.get((UUID) rs.getObject("rapid_insulin_id")))
                        .longActingInsulin(byId.get((UUID) rs.getObject("long_acting_insulin_id"))).build()));
            }
        }
        // No applied personal curve may exist (checked in checkNotModelled): the empty mock is exact.
        return new UserInsulinPreferencesService(repository, catalogService,
                mock(UserInsulinCurveRepository.class), toggles);
    }

    private void loadSettings(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select * from user_settings where user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next()) throw new IllegalStateException("An account with snapshots has no settings");
            settings = new UserSettingsDTO(null, userId, dbl(rs, "isf"), integer(rs, "carb_half_life"),
                    integer(rs, "max_cob_duration"), dbl(rs, "body_weight_kg"), dbl(rs, "isf_breakfast"),
                    dbl(rs, "isf_lunch"), dbl(rs, "isf_dinner"), dbl(rs, "isf_night"));
            settings.setCsfBreakfast(dbl(rs, "csf_breakfast"));
            settings.setCsfLunch(dbl(rs, "csf_lunch"));
            settings.setCsfDinner(dbl(rs, "csf_dinner"));
            settings.setCsfNight(dbl(rs, "csf_night"));
            settingsUpdatedAt = local(rs, "updated_at");
            settings.setTimezone(rs.getString("timezone"));
            settings.setUtcOffsetMinutes(integer(rs, "utc_offset_minutes"));
            String engine = rs.getString("prediction_engine");
            settings.setPredictionEngine(engine == null ? null : PredictionEngine.valueOf(engine));
        }
    }

    private void loadNotes(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select * from notes where user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                // Timestamps are read in the JVM zone, as Hibernate does in the app.
                Note n = new Note(userId, local(rs, "timestamp"), dbl(rs, "carbs"), dbl(rs, "insulin"),
                        rs.getString("meal"), null, dbl(rs, "glucose_value"), null, null);
                n.setId((UUID) rs.getObject("id"));
                n.setType(rs.getString("type"));
                n.setNutritionProfile(rs.getString("nutrition_profile"));
                n.setAbsorptionMode(rs.getString("absorption_mode"));
                n.setInsulinCode(rs.getString("insulin_code"));
                n.setActivityType(rs.getString("activity_type"));
                n.setIntensity(rs.getString("intensity"));
                n.setDurationMin(integer(rs, "duration_min"));
                n.setContextTags(rs.getString("context_tags"));
                n.setCreatedAt(local(rs, "created_at"));
                n.setUpdatedAt(local(rs, "updated_at"));
                notes.put(n.getId(), n);
            }
        }
    }

    private void loadCgm(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select date_timestamp, sgv, created_at from cgm_readings"
                + " where user_id=? and date_timestamp is not null order by date_timestamp")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                cgm.add(CgmReading.builder().userId(userId).dateTimestamp(rs.getLong(1))
                        .sgv(integer(rs, "sgv")).createdAt(rs.getTimestamp("created_at").toInstant()).build());
                readingStoredAt.put(rs.getLong(1), rs.getTimestamp("created_at").toInstant());
            }
        }
    }

    private void loadSnapshots(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "select * from forecast_snapshot where user_id=? order by made_at")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                ForecastSnapshot s = new ForecastSnapshot();
                s.setId((UUID) rs.getObject("id"));
                s.setUserId(userId);
                s.setNoteId((UUID) rs.getObject("note_id"));
                s.setMadeAt(rs.getTimestamp("made_at").toInstant());
                s.setEngine(rs.getString("engine"));
                s.setStartGlucose(dbl(rs, "start_glucose"));
                s.setPoints(rs.getString("points"));
                s.setCheck60Actual(dbl(rs, "check60_actual"));
                s.setCheck120Actual(dbl(rs, "check120_actual"));
                s.setExcluded(rs.getBoolean("excluded"));
                snapshots.add(s);
                modelVersions.put(s.getId(), rs.getString("model_version"));
            }
        }
    }

    private void loadNoteDeletions(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select created_at from chat_message"
                + " where user_id=? and text like 'Deleted note%'")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) noteDeletions.add(rs.getTimestamp(1).toInstant());
        }
    }

    private void checkNotModelled(Connection c) throws Exception {
        String[][] checks = {
                {"applied digital twin", "user_digital_twin where (applied or activity_applied) and"},
                {"applied personal insulin curve", "user_insulin_curve where applied and"},
                {"applied personal food factors", "user_food_response where status='APPLIED' and"},
                {"illness periods", "sick_segment where"}};
        for (String[] check : checks) {
            try (PreparedStatement ps = c.prepareStatement(
                    "select count(*) from " + check[1] + " user_id=?")) {
                ps.setObject(1, userId);
                ResultSet rs = ps.executeQuery();
                rs.next();
                if (rs.getInt(1) > 0) notModelled.add(check[0] + " (" + rs.getInt(1) + " rows)");
            }
        }
    }

    private static LocalDateTime local(ResultSet rs, String column) throws Exception {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toLocalDateTime();
    }

    private static Double dbl(ResultSet rs, String column) throws Exception {
        double v = rs.getDouble(column);
        return rs.wasNull() ? null : v;
    }

    private static Integer integer(ResultSet rs, String column) throws Exception {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }
}
