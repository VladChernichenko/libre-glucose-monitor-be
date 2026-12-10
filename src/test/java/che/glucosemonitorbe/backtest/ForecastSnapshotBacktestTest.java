package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.CgmDeviationModel;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Prospective backtest of the live forecast on the frozen forecast snapshots of one user in a
 * local database: each snapshot is recomputed from what was logged by its save moment and the
 * CGM trend at that moment (as {@code CgmFreshnessService} measures it), with today's model and
 * today's settings, for several CGM-deviation fade-outs, each with the deviation measured from the
 * 15-minute trend alone and from the smaller of it and the recent slope
 * ({@code CgmDeviationModel.recentSlopeCap}), and scored against the CGM.
 *
 * <p>Off by default. Run with
 * {@code FORECAST_SNAPSHOT_BACKTEST=1 BACKTEST_USER=<username> ./gradlew test --tests '*ForecastSnapshotBacktestTest*' -i}
 * ({@code DATABASE_URL}, {@code DB_USERNAME}, {@code DB_PASSWORD} as for the app).</p>
 */
@EnabledIfEnvironmentVariable(named = "FORECAST_SNAPSHOT_BACKTEST", matches = "1")
class ForecastSnapshotBacktestTest {

    private static final int[] HORIZONS = {30, 60, 120, 240};
    private static final int[] DECAYS = {0, 30, 60, 90, 120, 180, 240};
    private static final double MGDL_PER_MMOL = 18.0;
    private static final long TREND_WINDOW_MS = 15 * 60_000L, TREND_TOL_MS = 5 * 60_000L, FRESH_MS = 15 * 60_000L;
    private static final long RECENT_WINDOW_MS = 5 * 60_000L, RECENT_TOL_MS = 2 * 60_000L;

    record Snap(LocalDateTime t0, long t0Ms, double start, String kind, String points) {}
    record Cgm(long ms, double mmol) {}

    /** One user's logs, CGM and snapshots, and the live forecast service set up over them. */
    record Replay(String username, List<Cgm> cgm, List<Snap> snaps, GlucoseCalculationsService svc,
                  AtomicLong anchorMs) {

        /** The forecast recomputed at {@code s}, with the CGM trend and recent slope of that moment. */
        List<PredictionPointDTO> forecast(Snap s) {
            Double trend = trend(cgm, s.t0Ms());
            anchorMs.set(s.t0Ms());
            return svc.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                    .userId(username).currentGlucose(s.start()).predictionHorizonMinutes(240)
                    .currentTrendMmolPerMin(trend != null ? trend : Double.NaN)
                    .clientTimeInfo(ClientTimeInfo.builder().timestamp(s.t0().toString()).build())
                    .build()).getPredictionPath();
        }
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(env("DATABASE_URL", "jdbc:postgresql://localhost:5432/glucose_monitor"),
                env("DB_USERNAME", "glucose_monitor_user"), env("DB_PASSWORD", "glucose"));
    }

    static Replay load(Connection c) throws Exception {
        String username = env("BACKTEST_USER", "sergusson");
        UUID userId;
        String tz;
        try (PreparedStatement ps = c.prepareStatement(
                "select u.id, coalesce(s.timezone,'UTC') from users u join user_settings s on s.user_id=u.id where u.username=?")) {
            ps.setString(1, username);
            ResultSet rs = ps.executeQuery();
            rs.next();
            userId = (UUID) rs.getObject(1);
            tz = rs.getString(2);
        }
        UserSettingsDTO settings = settings(c, userId);
        List<Note> notes = notes(c, userId, tz);
        List<Cgm> cgm = cgm(c, userId);
        GlucoseCalculationsService svc = service(userId, username, settings, notes, rapidIob(c, userId));
        // The recent slope at the snapshot being replayed, as CgmFreshnessService reads it live.
        AtomicLong anchorMs = new AtomicLong();
        CgmFreshnessService recentSource = mock(CgmFreshnessService.class);
        when(recentSource.freshRecentTrendMmolPerMin(any(), any())).thenAnswer(inv -> {
            Double r = slope(cgm, anchorMs.get(), RECENT_WINDOW_MS, RECENT_TOL_MS);
            return r == null ? OptionalDouble.empty() : OptionalDouble.of(r);
        });
        ReflectionTestUtils.setField(svc, "cgmFreshnessService", recentSource);
        return new Replay(username, cgm, snaps(c, userId, tz), svc, anchorMs);
    }

    /**
     * The newest snapshot recomputed with the deviation from the 15-minute trend alone and with the
     * recent-slope cap, beside the frozen forecast and the CGM. Run with
     * {@code FORECAST_SNAPSHOT_BACKTEST=1 BACKTEST_USER=<username> ./gradlew test --tests '*ForecastSnapshotBacktestTest.replayLastSnapshot' -i}.
     */
    @Test
    void replayLastSnapshot() throws Exception {
        try (Connection c = connect()) {
            Replay r = load(c);
            Snap last = r.snaps().get(r.snaps().size() - 1);
            Map<Integer, Double> frozen = new TreeMap<>();
            for (JsonNode p : new ObjectMapper().readTree(last.points())) {
                frozen.put(p.get("minute").asInt(), p.get("mmol").asDouble());
            }
            boolean originalCap = CgmDeviationModel.recentSlopeCap;
            List<PredictionPointDTO> fifteenMin, recent;
            try {
                CgmDeviationModel.recentSlopeCap = false;
                fifteenMin = r.forecast(last);
                CgmDeviationModel.recentSlopeCap = true;
                recent = r.forecast(last);
            } finally {
                CgmDeviationModel.recentSlopeCap = originalCap;
            }
            System.out.printf("%nLast snapshot %s (%s), start %.1f, trend 15 min %s, recent %s mmol/L/min%n",
                    last.t0(), last.kind(), last.start(), fmt(trend(r.cgm(), last.t0Ms())),
                    fmt(slope(r.cgm(), last.t0Ms(), RECENT_WINDOW_MS, RECENT_TOL_MS)));
            System.out.println("  min  frozen  15min  recent    CGM");
            for (int m : new int[]{15, 30, 45, 60, 90, 120, 180, 240}) {
                System.out.printf("  %3d  %6s %6s %7s %6s%n", m, fmt(frozen.get(m)), fmt(at(fifteenMin, last, m)),
                        fmt(at(recent, last, m)), fmt(nearest(r.cgm(), last.t0Ms() + m * 60_000L, 5 * 60_000L)));
            }
        }
    }

    private static Double at(List<PredictionPointDTO> path, Snap s, int minute) {
        return path.stream().filter(p -> Duration.between(s.t0(), p.getTimestamp()).toMinutes() == minute)
                .map(PredictionPointDTO::getPredictedGlucose).findFirst().orElse(null);
    }

    private static String fmt(Double v) {
        return v == null ? "-" : String.format("%.2f", v).replaceAll("0$", "");
    }

    @Test
    void replaySnapshots() throws Exception {
        try (Connection c = connect()) {
            Replay r = load(c);
            List<Cgm> cgm = r.cgm();
            List<Snap> snaps = r.snaps();

            int original = CgmDeviationModel.decayMinutes;
            boolean originalRises = CgmDeviationModel.risesOnly;
            boolean originalCap = CgmDeviationModel.recentSlopeCap;
            try {
              for (boolean risesOnly : new boolean[]{true, false}) {
                CgmDeviationModel.risesOnly = risesOnly;
                System.out.printf("%n######## risesOnly=%s%n", risesOnly);
                for (String kindFilter : new String[]{"all", "meal", "prebolus", "correction", "hypo"}) {
                    System.out.printf("%n== %s ==%n", kindFilter);
                    for (int decay : DECAYS) {
                      for (boolean cap : new boolean[]{false, true}) {
                        CgmDeviationModel.decayMinutes = decay;
                        CgmDeviationModel.recentSlopeCap = cap;
                        TreeMap<Integer, double[]> acc = new TreeMap<>(); // h -> {n, sumAbs, sumErr}
                        for (Snap s : snaps) {
                            if (!kindFilter.equals("all") && !kindFilter.equals(s.kind())) continue;
                            List<PredictionPointDTO> path = r.forecast(s);
                            for (int h : HORIZONS) {
                                Double actual = nearest(cgm, s.t0Ms() + h * 60_000L, 5 * 60_000L);
                                Double pred = path.stream()
                                        .filter(p -> Duration.between(s.t0(), p.getTimestamp()).toMinutes() == h)
                                        .map(PredictionPointDTO::getPredictedGlucose).findFirst().orElse(null);
                                if (actual == null || pred == null) continue;
                                double[] a = acc.computeIfAbsent(h, k -> new double[3]);
                                a[0]++;
                                a[1] += Math.abs(actual - pred);
                                a[2] += actual - pred;
                            }
                        }
                        StringBuilder row = new StringBuilder(String.format("decay %3d %-6s:", decay,
                                cap ? "recent" : "15min"));
                        acc.forEach((h, a) -> row.append(String.format("  +%3d n=%3d MAE %.2f bias %+.2f",
                                h, (int) a[0], a[1] / a[0], a[2] / a[0])));
                        System.out.println(row);
                      }
                    }
                }
              }
            } finally {
                CgmDeviationModel.decayMinutes = original;
                CgmDeviationModel.risesOnly = originalRises;
                CgmDeviationModel.recentSlopeCap = originalCap;
            }
        }
    }

    /** The user's rapid insulin from the catalog (DIA, peak), as {@code UserInsulinPreferencesService} reads it. */
    static RapidInsulinIobParameters rapidIob(Connection c, UUID userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select ic.dia_hours, ic.peak_minutes from user_insulin_preferences p"
                + " join insulin_catalog ic on ic.id=p.rapid_insulin_id where p.user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next()) throw new IllegalStateException("No rapid insulin preference for " + userId);
            return new RapidInsulinIobParameters(rs.getDouble(1), rs.getDouble(2));
        }
    }

    static GlucoseCalculationsService service(UUID userId, String username, UserSettingsDTO settings,
                                              List<Note> notes, RapidInsulinIobParameters rapidIob) {
        UserSettingsService settingsService = mock(UserSettingsService.class);
        when(settingsService.getUserSettings(any())).thenReturn(settings);
        UserInsulinPreferencesService prefs = mock(UserInsulinPreferencesService.class);
        when(prefs.getRapidIobParameters(any())).thenReturn(rapidIob);
        when(prefs.getLongActingDurationHours(any())).thenReturn(BasalInsulinResolver.DEFAULT_DURATION_HOURS);
        FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);
        when(toggles.isHovorkaModelEnabled()).thenReturn(true);
        when(toggles.isNutritionAwarePredictionEnabled()).thenReturn(true);
        NoteRepository repo = mock(NoteRepository.class);
        when(repo.findByUserIdAndTimestampBetween(eq(userId), any(), any())).thenAnswer(inv -> {
            LocalDateTime a = inv.getArgument(1), b = inv.getArgument(2);
            return notes.stream().filter(n -> !n.getTimestamp().isBefore(a) && !n.getTimestamp().isAfter(b)).toList();
        });
        UserService users = mock(UserService.class);
        when(users.getUserByUsername(username)).thenReturn(UserDto.builder().id(userId).username(username).build());
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaGlucosePredictionService hovorka = new HovorkaGlucosePredictionService(
                new HovorkaParameterService(settingsService, mock(DigitalTwinService.class), new FeatureToggleConfig()),
                new HovorkaOdeSolver(gut), new BasalInsulinResolver(), prefs, gut, settingsService,
                PredictionResidualProvider.NONE);
        // As production: Gamma absorption unless GAMMA_ABSORPTION=false.
        hovorka.setGammaAbsorptionEnabled(!"false".equalsIgnoreCase(System.getenv("GAMMA_ABSORPTION")));
        GlucoseCalculationsService svc = new GlucoseCalculationsService(
                mock(CarbsOnBoardService.class), mock(InsulinCalculatorService.class), repo, users, prefs,
                new ObjectMapper(), toggles, settingsService, new NoteToCarbsEntryMapper(toggles, new ObjectMapper()));
        ReflectionTestUtils.setField(svc, "hovorkaService", hovorka);
        return svc;
    }

    static UserSettingsDTO settings(Connection c, UUID userId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select * from user_settings where user_id=?")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            rs.next();
            UserSettingsDTO s = new UserSettingsDTO();
            s.setUserId(userId);
            s.setIsf(dbl(rs, "isf"));
            s.setIsfBreakfast(dbl(rs, "isf_breakfast"));
            s.setIsfLunch(dbl(rs, "isf_lunch"));
            s.setIsfDinner(dbl(rs, "isf_dinner"));
            s.setIsfNight(dbl(rs, "isf_night"));
            s.setGramsPerUnitBreakfast(dbl(rs, "grams_per_unit_breakfast"));
            s.setGramsPerUnitLunch(dbl(rs, "grams_per_unit_lunch"));
            s.setGramsPerUnitDinner(dbl(rs, "grams_per_unit_dinner"));
            s.setGramsPerUnitNight(dbl(rs, "grams_per_unit_night"));
            s.setBodyWeightKg(dbl(rs, "body_weight_kg"));
            Double half = dbl(rs, "carb_half_life");
            s.setCarbHalfLife(half != null ? half.intValue() : 45);
            s.setMaxCOBDuration(240);
            s.setTimezone(rs.getString("timezone"));
            return s;
        }
    }

    static List<Note> notes(Connection c, UUID userId, String tz) throws Exception {
        List<Note> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select id, timestamp at time zone ? ts, carbs, insulin, meal,"
                + " type, nutrition_profile::text np, absorption_mode, insulin_code from notes where user_id=?")) {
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
                out.add(n);
            }
        }
        return out;
    }

    static List<Cgm> cgm(Connection c, UUID userId) throws Exception {
        List<Cgm> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select date_timestamp, sgv from cgm_readings"
                + " where user_id=? and sgv is not null order by date_timestamp")) {
            ps.setObject(1, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) out.add(new Cgm(rs.getLong(1), rs.getDouble(2) / MGDL_PER_MMOL));
        }
        return out;
    }

    private static List<Snap> snaps(Connection c, UUID userId, String tz) throws Exception {
        List<Snap> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select s.made_at at time zone ? t0,"
                + " (extract(epoch from s.made_at)*1000)::bigint ms, s.start_glucose, n.meal, n.type, n.carbs,"
                + " s.points::text points"
                + " from forecast_snapshot s join notes n on n.id=s.note_id"
                + " where s.user_id=? and not s.excluded and s.start_glucose is not null order by s.made_at")) {
            ps.setString(1, tz);
            ps.setObject(2, userId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                String meal = rs.getString("meal") == null ? "" : rs.getString("meal").toLowerCase();
                Double carbs = dbl(rs, "carbs");
                String kind = "hypo_treatment".equals(rs.getString("type")) || meal.startsWith("hypo") ? "hypo"
                        : carbs != null && carbs >= 10 ? "meal"
                        : meal.startsWith("pre") ? "prebolus" : "correction";
                out.add(new Snap(rs.getTimestamp("t0").toLocalDateTime(), rs.getLong("ms"),
                        rs.getDouble("start_glucose"), kind, rs.getString("points")));
            }
        }
        return out;
    }

    /** As {@code CgmFreshnessService.freshTrendMmolPerMin}, at {@code nowMs}. */
    static Double trend(List<Cgm> cgm, long nowMs) {
        return slope(cgm, nowMs, TREND_WINDOW_MS, TREND_TOL_MS);
    }

    /** As {@code CgmFreshnessService}'s slopes: newest fresh reading back to the one nearest {@code windowMs} before it. */
    static Double slope(List<Cgm> cgm, long nowMs, long windowMs, long tolMs) {
        Cgm newest = null;
        for (Cgm r : cgm) if (r.ms() <= nowMs) newest = r;
        if (newest == null || nowMs - newest.ms() > FRESH_MS) return null;
        long target = newest.ms() - windowMs;
        Cgm earlier = null;
        for (Cgm r : cgm) {
            if (Math.abs(r.ms() - target) > tolMs) continue;
            if (earlier == null || Math.abs(r.ms() - target) < Math.abs(earlier.ms() - target)) earlier = r;
        }
        if (earlier == null) return null;
        return (newest.mmol() - earlier.mmol()) / ((newest.ms() - earlier.ms()) / 60_000.0);
    }

    private static Double nearest(List<Cgm> cgm, long ms, long tol) {
        Cgm best = null;
        for (Cgm r : cgm) {
            if (Math.abs(r.ms() - ms) > tol) continue;
            if (best == null || Math.abs(r.ms() - ms) < Math.abs(best.ms() - ms)) best = r;
        }
        return best == null ? null : best.mmol();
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
