package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.GlucoseCalculationsResponse;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.DigitalTwinResidualProvider;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Head-to-head replay of the two forecast engines on one user's own data in a local database,
 * scored with {@link EngineComparison} and judged by its pass rule for keeping the empirical
 * engine as the default.
 *
 * <p>Every anchor is forecast once through {@link GlucoseCalculationsService} with the user's
 * engine set to {@code BOTH}: the response's main path is exactly what a {@code HOVORKA} user is
 * shown and its second path exactly what an {@code EMPIRICAL} user is shown, from the same notes,
 * settings, start glucose and CGM trend. Only notes timestamped up to the anchor are seen.</p>
 *
 * <p>Two anchor sets, scored separately:</p>
 * <ul>
 *   <li><b>hourly</b>: every hour on the hour in the period, wherever a CGM reading from the last
 *       15 min gives the start glucose. Covers nights and quiet hours, where most lows are.</li>
 *   <li><b>logged moments</b>: the saved {@code forecast_snapshot} rows (the moments a forecast was
 *       shown at a logged meal or dose), with their stored start glucose.</li>
 * </ul>
 *
 * <p>Kept as live as a replay can be: feature switches are read from
 * {@code src/main/resources/application.yml} with the same environment overrides as the app; the
 * user's applied digital twin, applied personal insulin curve and settings come from the database.
 * Not replayed: per-food absorption factors (Hovorka only), sick-mode multipliers, and any
 * {@code .env} file the app may load (set those switches as environment variables to match).
 * Both engines use today's code and today's settings for every anchor.</p>
 *
 * <p>Off by default. Run with
 * {@code ENGINE_BACKTEST=1 BACKTEST_USER=<username> ./gradlew test --tests '*EngineHeadToHeadBacktestTest*' -i}
 * Optional: {@code BACKTEST_FROM} / {@code BACKTEST_TO} (local dates, default 2026-12-01 to today),
 * {@code DATABASE_URL}, {@code DB_USERNAME}, {@code DB_PASSWORD} as for the app.</p>
 */
@EnabledIfEnvironmentVariable(named = "ENGINE_BACKTEST", matches = "1")
class EngineHeadToHeadBacktestTest {

    private static final long MIN_MS = 60_000L;
    private static final long FRESH_MS = 15 * MIN_MS;
    private static final long RECENT_WINDOW_MS = 5 * MIN_MS, RECENT_TOL_MS = 2 * MIN_MS;
    private static final int HORIZON_MIN = 240;

    record Anchor(LocalDateTime t0, long t0Ms, double start) {}

    @Test
    void replayBothEngines() throws Exception {
        String url = env("DATABASE_URL", "jdbc:postgresql://localhost:5432/glucose_monitor");
        String username = env("BACKTEST_USER", "sergusson");
        LocalDate from = LocalDate.parse(env("BACKTEST_FROM", "2026-12-01"));
        FeatureToggleConfig toggles = liveToggles();
        try (Connection c = DriverManager.getConnection(url, env("DB_USERNAME", "glucose_monitor_user"),
                env("DB_PASSWORD", "glucose"))) {
            UUID userId;
            String tz;
            String storedEngine;
            try (PreparedStatement ps = c.prepareStatement("select u.id, coalesce(s.timezone,'UTC'), s.prediction_engine"
                    + " from users u join user_settings s on s.user_id=u.id where u.username=?")) {
                ps.setString(1, username);
                ResultSet rs = ps.executeQuery();
                if (!rs.next()) throw new IllegalStateException("No user with settings named " + username);
                userId = (UUID) rs.getObject(1);
                tz = rs.getString(2);
                storedEngine = rs.getString(3);
            }
            ZoneId zone = ZoneId.of(tz);
            LocalDate to = Optional.ofNullable(System.getenv("BACKTEST_TO")).filter(s -> !s.isBlank())
                    .map(LocalDate::parse).orElse(LocalDate.now(zone));
            LocalDateTime fromT = from.atStartOfDay(), toT = to.plusDays(1).atStartOfDay();

            UserSettingsDTO settings = ForecastSnapshotBacktestTest.settings(c, userId);
            settings.setPredictionEngine(PredictionEngine.BOTH);
            List<Note> notes = notes(c, userId, tz);
            List<ForecastSnapshotBacktestTest.Cgm> cgm = ForecastSnapshotBacktestTest.cgm(c, userId);
            EngineComparison.Cgm trace = trace(cgm);
            RapidInsulinIobParameters catalog = ForecastSnapshotBacktestTest.rapidIob(c, userId);
            RapidInsulinIobParameters rapidIob = toggles.isPersonalInsulinCurveEnabled()
                    ? personalCurve(c, userId).orElse(catalog) : catalog;
            UserDigitalTwin twin = twin(c, userId);
            DigitalTwinService twins = twinService(userId, twin, toggles);

            System.out.printf("%nEngine head-to-head for %s (%s), %s to %s; stored engine %s%n",
                    username, tz, from, to, storedEngine);
            System.out.printf("Switches: hovorka=%s gamma=%s digitalTwin=%s twinSpeed=%s empiricalTwin=%s"
                            + " activityLogging=%s personalInsulinCurve=%s nutritionAware=%s%n",
                    toggles.isHovorkaModelEnabled(), toggles.isGammaAbsorptionEnabled(), toggles.isDigitalTwinEnabled(),
                    toggles.isTwinAbsorptionSpeedEnabled(), toggles.isEmpiricalTwinEnabled(),
                    toggles.isActivityLoggingEnabled(), toggles.isPersonalInsulinCurveEnabled(),
                    toggles.isNutritionAwarePredictionEnabled());
            System.out.printf("Insulin curve %.1f h / peak %.0f min (%s); digital twin %s; %d notes, %d CGM readings%n",
                    rapidIob.diaHours(), rapidIob.peakMinutes(), rapidIob.equals(catalog) ? "catalog" : "personal",
                    twins.activeScales(userId).map(Object::toString).orElse("not applied"), notes.size(), cgm.size());
            System.out.printf("Applied per-food factors not replayed: %d%n", appliedFoodFactors(c, userId));
            if (!toggles.isHovorkaModelEnabled() || !toggles.isEmpiricalTwinEnabled()) {
                throw new IllegalStateException("Both hovorka-model-enabled and empirical-twin-enabled must be on to compare");
            }

            AtomicLong anchorMs = new AtomicLong();
            GlucoseCalculationsService svc = service(userId, username, settings, notes, rapidIob, toggles, twins);
            CgmFreshnessService recentSource = mock(CgmFreshnessService.class);
            when(recentSource.freshRecentTrendMmolPerMin(any(), any())).thenAnswer(inv -> {
                Double r = ForecastSnapshotBacktestTest.slope(cgm, anchorMs.get(), RECENT_WINDOW_MS, RECENT_TOL_MS);
                return r == null ? OptionalDouble.empty() : OptionalDouble.of(r);
            });
            ReflectionTestUtils.setField(svc, "cgmFreshnessService", recentSource);

            EngineComparison hourly = score("hourly", hourlyAnchors(cgm, fromT, toT, zone), svc, username,
                    cgm, trace, anchorMs);
            EngineComparison logged = score("logged moments", snapshotAnchors(c, userId, tz, fromT, toT), svc,
                    username, cgm, trace, anchorMs);
            System.out.print(hourly.report());
            System.out.print(logged.report());
            EngineComparison.Outcome overall = EngineComparison.overall(hourly.verdict(), logged.verdict());
            System.out.printf("%nOVERALL: %s (keep empirical as default only on PASS)%n", overall);
            assertThat(hourly.anchors).as("hourly anchors in the period").isPositive();
        }
    }

    private static EngineComparison score(String set, List<Anchor> anchors, GlucoseCalculationsService svc,
                                          String username, List<ForecastSnapshotBacktestTest.Cgm> cgm,
                                          EngineComparison.Cgm trace, AtomicLong anchorMs) {
        EngineComparison out = new EngineComparison(set);
        for (Anchor a : anchors) {
            Double trend = ForecastSnapshotBacktestTest.trend(cgm, a.t0Ms());
            anchorMs.set(a.t0Ms());
            GlucoseCalculationsResponse r = svc.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                    .userId(username).currentGlucose(a.start()).predictionHorizonMinutes(HORIZON_MIN)
                    .currentTrendMmolPerMin(trend != null ? trend : Double.NaN)
                    .clientTimeInfo(ClientTimeInfo.builder().timestamp(a.t0().toString()).build())
                    .build());
            out.add(a.t0().toLocalDate().toString(), a.t0Ms(), grid(a.t0(), r.getPredictionPath()),
                    grid(a.t0(), r.getEmpiricalPredictionPath()), trace);
        }
        return out;
    }

    /** A path on the 5-min grid, index = minute / 5, up to +240; null where the path has no point. */
    static Double[] grid(LocalDateTime t0, List<PredictionPointDTO> path) {
        if (path == null) return null;
        Double[] g = new Double[HORIZON_MIN / 5 + 1];
        for (PredictionPointDTO p : path) {
            long m = Duration.between(t0, p.getTimestamp()).toMinutes();
            if (m > 0 && m <= HORIZON_MIN && m % 5 == 0 && p.getPredictedGlucose() != null) {
                g[(int) (m / 5)] = p.getPredictedGlucose();
            }
        }
        return g;
    }

    static EngineComparison.Cgm trace(List<ForecastSnapshotBacktestTest.Cgm> cgm) {
        long[] ms = new long[cgm.size()];
        double[] mmol = new double[cgm.size()];
        for (int i = 0; i < ms.length; i++) {
            ms[i] = cgm.get(i).ms();
            mmol[i] = cgm.get(i).mmol();
        }
        return new EngineComparison.Cgm(ms, mmol);
    }

    /** Every hour on the hour with a CGM reading in the 15 min before it; start = that reading. */
    static List<Anchor> hourlyAnchors(List<ForecastSnapshotBacktestTest.Cgm> cgm, LocalDateTime from,
                                      LocalDateTime to, ZoneId zone) {
        List<Anchor> out = new ArrayList<>();
        int j = 0;
        for (LocalDateTime t = from; t.isBefore(to); t = t.plusHours(1)) {
            long ms = t.atZone(zone).toInstant().toEpochMilli();
            while (j + 1 < cgm.size() && cgm.get(j + 1).ms() <= ms) j++;
            if (cgm.isEmpty() || cgm.get(j).ms() > ms || ms - cgm.get(j).ms() > FRESH_MS) continue;
            out.add(new Anchor(t, ms, cgm.get(j).mmol()));
        }
        return out;
    }

    private static List<Anchor> snapshotAnchors(Connection c, UUID userId, String tz, LocalDateTime from,
                                                LocalDateTime to) throws Exception {
        List<Anchor> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select made_at at time zone ? t0,"
                + " (extract(epoch from made_at)*1000)::bigint ms, start_glucose from forecast_snapshot"
                + " where user_id=? and not excluded and start_glucose is not null"
                + " and made_at at time zone ? >= ? and made_at at time zone ? < ? order by made_at")) {
            ps.setString(1, tz);
            ps.setObject(2, userId);
            ps.setString(3, tz);
            ps.setTimestamp(4, Timestamp.valueOf(from));
            ps.setString(5, tz);
            ps.setTimestamp(6, Timestamp.valueOf(to));
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                out.add(new Anchor(rs.getTimestamp("t0").toLocalDateTime(), rs.getLong("ms"),
                        rs.getDouble("start_glucose")));
            }
        }
        return out;
    }

    /** As {@code ForecastSnapshotBacktestTest.notes}, plus the activity fields both engines read. */
    static List<Note> notes(Connection c, UUID userId, String tz) throws Exception {
        List<Note> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select id, timestamp at time zone ? ts, carbs, insulin, meal,"
                + " type, nutrition_profile::text np, absorption_mode, insulin_code, activity_type, intensity,"
                + " duration_min, context_tags::text tags from notes where user_id=?")) {
            ps.setString(1, tz);
            ps.setObject(2, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                Note n = new Note(userId, rs.getTimestamp("ts").toLocalDateTime(), dbl(rs, "carbs"),
                        dbl(rs, "insulin"), rs.getString("meal"), null, null, null, null);
                n.setId((UUID) rs.getObject("id"));
                n.setType(rs.getString("type"));
                n.setNutritionProfile(rs.getString("np"));
                n.setAbsorptionMode(rs.getString("absorption_mode"));
                n.setInsulinCode(rs.getString("insulin_code"));
                n.setActivityType(rs.getString("activity_type"));
                n.setIntensity(rs.getString("intensity"));
                int d = rs.getInt("duration_min");
                n.setDurationMin(rs.wasNull() ? null : d);
                n.setContextTags(rs.getString("tags"));
                out.add(n);
            }
        }
        return out;
    }

    /** The user's applied personal curve for the current rapid insulin, as UserInsulinPreferencesService picks it. */
    private static Optional<RapidInsulinIobParameters> personalCurve(Connection c, UUID userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select uc.dia_hours, uc.peak_minutes from user_insulin_curve uc"
                + " join user_insulin_preferences p on p.user_id=uc.user_id"
                + " join insulin_catalog ic on ic.id=p.rapid_insulin_id and ic.code=uc.insulin_code"
                + " where uc.user_id=? and uc.applied and uc.dia_hours>0 and uc.peak_minutes>0")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? Optional.of(new RapidInsulinIobParameters(rs.getDouble(1), rs.getDouble(2)))
                    : Optional.empty();
        }
    }

    private static UserDigitalTwin twin(Connection c, UUID userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select isf_scale, ag_scale, tmax_g_scale, egp_scale,"
                + " uncertainty_sd_grid, applied, activity_gain_scale, activity_tail_half_life_min, activity_applied,"
                + " absorption_model from user_digital_twin where user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next()) return null;
            UserDigitalTwin t = new UserDigitalTwin();
            t.setUserId(userId);
            t.setIsfScale(dbl(rs, "isf_scale"));
            t.setAgScale(dbl(rs, "ag_scale"));
            t.setTMaxGScale(dbl(rs, "tmax_g_scale"));
            t.setEgpScale(dbl(rs, "egp_scale"));
            t.setUncertaintySdGrid(rs.getString("uncertainty_sd_grid"));
            t.setApplied(rs.getBoolean("applied"));
            t.setActivityGainScale(dbl(rs, "activity_gain_scale"));
            t.setActivityTailHalfLifeMin(dbl(rs, "activity_tail_half_life_min"));
            t.setActivityApplied(rs.getBoolean("activity_applied"));
            t.setAbsorptionModel(rs.getString("absorption_model"));
            return t;
        }
    }

    /** The real DigitalTwinService over the stored row, so the live rules decide whether it applies. */
    private static DigitalTwinService twinService(UUID userId, UserDigitalTwin twin, FeatureToggleConfig toggles) {
        UserDigitalTwinRepository repo = mock(UserDigitalTwinRepository.class);
        when(repo.findByUserId(userId)).thenReturn(Optional.ofNullable(twin));
        return new DigitalTwinService(repo, toggles);
    }

    private static int appliedFoodFactors(Connection c, UUID userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "select count(*) from user_food_response where user_id=? and status='APPLIED'")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            rs.next();
            return rs.getInt(1);
        } catch (Exception e) {
            return -1;
        }
    }

    static GlucoseCalculationsService service(UUID userId, String username, UserSettingsDTO settings,
                                              List<Note> notes, RapidInsulinIobParameters rapidIob,
                                              FeatureToggleConfig toggles, DigitalTwinService twins) {
        UserSettingsService settingsService = mock(UserSettingsService.class);
        when(settingsService.getUserSettings(any())).thenReturn(settings);
        UserInsulinPreferencesService prefs = mock(UserInsulinPreferencesService.class);
        when(prefs.getRapidIobParameters(any())).thenReturn(rapidIob);
        when(prefs.getLongActingDurationHours(any())).thenReturn(BasalInsulinResolver.DEFAULT_DURATION_HOURS);
        NoteRepository repo = mock(NoteRepository.class);
        when(repo.findByUserIdAndTimestampBetween(eq(userId), any(), any())).thenAnswer(inv -> {
            LocalDateTime a = inv.getArgument(1), b = inv.getArgument(2);
            return notes.stream().filter(n -> !n.getTimestamp().isBefore(a) && !n.getTimestamp().isAfter(b)).toList();
        });
        UserService users = mock(UserService.class);
        when(users.getUserByUsername(username)).thenReturn(UserDto.builder().id(userId).username(username).build());
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService hovorka = new HovorkaGlucosePredictionService(
                new HovorkaParameterService(settingsService, twins, toggles),
                new HovorkaOdeSolver(gut), new BasalInsulinResolver(), prefs, gut, settingsService,
                new DigitalTwinResidualProvider(twins));
        hovorka.setGammaAbsorptionEnabled(toggles.isGammaAbsorptionEnabled());
        GlucoseCalculationsService svc = new GlucoseCalculationsService(
                mock(CarbsOnBoardService.class), mock(InsulinCalculatorService.class), repo, users, prefs,
                new ObjectMapper(), toggles, settingsService, new NoteToCarbsEntryMapper(toggles, new ObjectMapper()));
        ReflectionTestUtils.setField(svc, "hovorkaService", hovorka);
        return svc;
    }

    /**
     * The app's feature switches: {@code app.features} from the main application.yml (the test
     * classpath has its own), resolved with environment overrides as Spring Boot does.
     */
    static FeatureToggleConfig liveToggles() throws Exception {
        File yml = new File("src/main/resources/application.yml");
        if (!yml.isFile()) throw new IllegalStateException("Run from the project directory: " + yml.getAbsolutePath());
        StandardEnvironment env = new StandardEnvironment();
        for (PropertySource<?> ps : new YamlPropertySourceLoader().load("application.yml", new FileSystemResource(yml))) {
            env.getPropertySources().addLast(ps);
        }
        return Binder.get(env).bind("app.features", FeatureToggleConfig.class).orElseGet(FeatureToggleConfig::new);
    }

    private static Double dbl(ResultSet rs, String col) throws Exception {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
