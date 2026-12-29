package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.basal.BasalNightHistory;
import che.glucosemonitorbe.basal.BasalNightHistory.Night;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.basal.BasalNightWindow;
import che.glucosemonitorbe.basal.BasalSuggestionService;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.TwinProposalSource;
import che.glucosemonitorbe.coefficients.TwinScaleReset;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.BasalSuggestionDTO;
import che.glucosemonitorbe.dto.IsfMealWindowDTO;
import che.glucosemonitorbe.dto.IsfMealWindowProfileResponse;
import che.glucosemonitorbe.dto.IsfMealWindowSuggestionDTO;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameterService;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.hovorka.learning.Regime;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.WindowScaleFitter;
import che.glucosemonitorbe.repository.BasalSuggestionStateRepository;
import che.glucosemonitorbe.repository.GlycemicEventRepository;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserInsulinCurveRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.CarbRatioMealWindowProfileService;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.DigitalTwinService;
import che.glucosemonitorbe.service.IsfMealWindowProfileService;
import che.glucosemonitorbe.service.IsfMealWindowSuggestionService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickProfileService;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What {@code twin-proposals-enabled} would do for the accounts of the local database: the real nightly
 * calibration, twin proposals and long-acting dose advice run on their history, and why there is nothing
 * to propose where that is the case.
 *
 * <p>Off by default. Run with
 * {@code TWIN_PROPOSAL_BACKTEST=1 ./gradlew test --rerun --tests '*TwinProposalBacktestTest' -i}
 * ({@code DATABASE_URL}, {@code DB_USERNAME}, {@code DB_PASSWORD} as for the app). The session is
 * read-only and every repository is a mock over the loaded rows. Only aggregates are printed, accounts
 * by the start of their id. Calibration always looks at the last 30 days before now.</p>
 */
@EnabledIfEnvironmentVariable(named = "TWIN_PROPOSAL_BACKTEST", matches = "1")
class TwinProposalBacktestTest {

    private static final int CALIBRATION_DAYS = 30;

    private CoefficientBacktestData data;
    private UUID userId;
    private ZoneId zone;
    private List<GlycemicEvent> glycemicEvents;
    private GlycemicEventRepository eventRepository;

    /** What one nightly run left behind. */
    private record Fit(DigitalTwinCalibrator.Result result, PredictionReplayEngine train,
                       PredictionReplayEngine val, UserDigitalTwin twin, List<TwinWindowScale> rows) {}

    @Test
    void proposalsAndNightsOnLocalHistory() throws Exception {
        // It logs whole account ids.
        ((Logger) LoggerFactory.getLogger(DigitalTwinCalibrationService.class)).setLevel(Level.WARN);
        try (Connection c = DriverManager.getConnection(
                env("DATABASE_URL", "jdbc:postgresql://localhost:5432/glucose_monitor"),
                env("DB_USERNAME", "glucose_monitor_user"), env("DB_PASSWORD", "glucose"))) {
            requireReadOnly(c);
            List<UUID> accounts = accounts(c);
            System.out.printf("%naccounts with settings and sensor data: %d, now %s%n", accounts.size(), Instant.now());
            for (UUID id : accounts) {
                load(c, id);
                System.out.printf("%n######## account %s%n", id.toString().substring(0, 6));
                data.notModelled().forEach(w -> System.out.println("WARNING not modelled: " + w));
                inputs();
                calibration();
                nights();
            }
        }
    }

    private static void requireReadOnly(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute("set default_transaction_read_only = on");
            ResultSet rs = s.executeQuery("show transaction_read_only");
            rs.next();
            assertEquals("on", rs.getString(1), "the session must be read-only");
        }
    }

    private static List<UUID> accounts(Connection c) throws Exception {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("select s.user_id from user_settings s join users u on"
                + " u.id=s.user_id join cgm_readings r on r.user_id=s.user_id where u.email not like ?"
                + " group by s.user_id order by count(*) desc")) {
            ps.setString(1, DigitalTwinCalibrationService.SEED_EMAIL_PATTERN);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) out.add((UUID) rs.getObject(1));
        }
        return out;
    }

    private void load(Connection c, UUID id) throws Exception {
        userId = id;
        data = CoefficientBacktestData.load(c, id, "backtest");
        zone = UserZones.resolve(data.settings.getTimezone(), data.settings.getUtcOffsetMinutes());
        data.toggles.setCoefficientVerificationEnabled(true);
        data.toggles.setTwinProposalsEnabled(true);
        // Not a proposal; no account may have an applied curve (a warning is printed otherwise).
        data.toggles.setPersonalInsulinCurveEnabled(false);
        when(data.readings.findByUserIdAndDateTimestampGreaterThanOrderByDateTimestampAsc(any(), anyLong()))
                .thenAnswer(inv -> data.cgm.stream()
                        .filter(r -> r.getDateTimestamp() > inv.<Long>getArgument(1)).toList());

        glycemicEvents = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "select category, state, window_start, window_end from glycemic_events where user_id=?")) {
            ps.setObject(1, id);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                // Read in the JVM zone, as Hibernate does in the app.
                glycemicEvents.add(GlycemicEvent.builder().userId(id)
                        .category(GlycemicEvent.Category.valueOf(rs.getString(1)))
                        .state(GlycemicEvent.State.valueOf(rs.getString(2)))
                        .windowStart(rs.getTimestamp(3).toLocalDateTime())
                        .windowEnd(rs.getTimestamp(4).toLocalDateTime()).build());
            }
        }
        eventRepository = mock(GlycemicEventRepository.class);
        when(eventRepository.findByUserIdAndStateIn(any(), any())).thenAnswer(inv -> glycemicEvents.stream()
                .filter(e -> inv.<Collection<?>>getArgument(1).contains(e.getState())).toList());
        when(eventRepository.findByUserIdAndStateInAndWindowEndAfter(any(), any(), any())).thenAnswer(inv ->
                glycemicEvents.stream().filter(e -> inv.<Collection<?>>getArgument(1).contains(e.getState())
                        && e.getWindowEnd().isAfter(inv.getArgument(2))).toList());
    }

    // -- What was logged ---------------------------------------------------------

    private void inputs() {
        LocalDateTime from = LocalDateTime.now(zone).minusDays(CALIBRATION_DAYS);
        List<Note> notes = data.notes.values().stream().filter(n -> !n.getTimestamp().isBefore(from)).toList();
        List<Note> corrections = notes.stream().filter(Note::isCorrectionBolus).toList();
        List<Note> meals = notes.stream()
                .filter(n -> !n.isHypoTreatment() && n.getCarbs() != null && n.getCarbs() >= 10).toList();
        System.out.printf("readings %d, %s to %s%n", data.cgm.size(), wall(data.cgm.get(0)).toLocalDate(),
                wall(data.cgm.get(data.cgm.size() - 1)).toLocalDate());
        System.out.printf("last %d days: \"Correction\" boluses %d (at >= %.0f mmol/L: %d, below: %d, no reading: %d); "
                        + "other carb-free rapid boluses %d; meals >= 10 g %d (own bolus on the note: %d); "
                        + "hypo treatments %d; activities %d; long-acting doses %d%n",
                CALIBRATION_DAYS, corrections.size(), PredictionReplayEngine.MIN_CORRECTION_GLUCOSE_MMOL,
                corrections.stream().filter(n -> atDose(n) >= PredictionReplayEngine.MIN_CORRECTION_GLUCOSE_MMOL).count(),
                corrections.stream().filter(n -> atDose(n) < PredictionReplayEngine.MIN_CORRECTION_GLUCOSE_MMOL).count(),
                corrections.stream().filter(n -> Double.isNaN(atDose(n))).count(),
                notes.stream().filter(n -> !n.isLongActing() && dosed(n) && !n.isCorrectionBolus()
                        && (n.getCarbs() == null || n.getCarbs() == 0)).count(),
                meals.size(), meals.stream().filter(TwinProposalBacktestTest::dosed).count(),
                notes.stream().filter(Note::isHypoTreatment).count(), notes.stream().filter(Note::isActivity).count(),
                notes.stream().filter(n -> n.isLongActing() && dosed(n)).count());
        surroundings("corrections at a high reading", notes, corrections.stream()
                .filter(n -> atDose(n) >= PredictionReplayEngine.MIN_CORRECTION_GLUCOSE_MMOL).toList());
        surroundings("meals >= 10 g", notes, meals);
    }

    /** What the log holds around each of {@code doses}; the counts overlap. Context, not the event rule. */
    private void surroundings(String label, List<Note> notes, List<Note> doses) {
        System.out.printf("  %s, on %d days: carbs in the 3 h before to 2 h after %d; another rapid bolus within 30 min %d, "
                        + "90 min %d; hypo treatment in the 5 h after %d; unexplained move in the 5 h after %d%n", label,
                doses.stream().map(n -> n.getTimestamp().toLocalDate()).distinct().count(),
                near(notes, doses, -180, 120, n -> n.getCarbs() != null && n.getCarbs() > 0),
                near(notes, doses, -30, 30, n -> dosed(n) && !n.isLongActing()),
                near(notes, doses, -90, 90, n -> dosed(n) && !n.isLongActing()),
                near(notes, doses, 0, 300, Note::isHypoTreatment),
                doses.stream().filter(d -> glycemicEvents.stream()
                        .filter(e -> e.getState() != GlycemicEvent.State.DISMISSED
                                && e.getCategory() != GlycemicEvent.Category.DAWN_PHENOMENON)
                        .anyMatch(e -> e.getWindowStart().isBefore(d.getTimestamp().plusHours(5))
                                && e.getWindowEnd().isAfter(d.getTimestamp()))).count());
    }

    private static long near(List<Note> notes, List<Note> doses, int fromMin, int toMin, Predicate<Note> what) {
        return doses.stream().filter(d -> notes.stream().anyMatch(n -> n != d && what.test(n)
                && !n.getTimestamp().isBefore(d.getTimestamp().plusMinutes(fromMin))
                && !n.getTimestamp().isAfter(d.getTimestamp().plusMinutes(toMin)))).count();
    }

    /** The reading within 5 min of the dose [mmol/L], NaN without one. */
    private double atDose(Note n) {
        long at = PredictionReplayEngine.toEpochMs(n.getTimestamp(), zone);
        return data.cgm.stream().filter(r -> Math.abs(r.getDateTimestamp() - at) <= 300_000)
                .min((a, b) -> Long.compare(Math.abs(a.getDateTimestamp() - at), Math.abs(b.getDateTimestamp() - at)))
                .map(r -> r.getSgv() / 18.0182).orElse(Double.NaN);
    }

    private static boolean dosed(Note n) {
        return n.getInsulin() != null && n.getInsulin() > 0;
    }

    private LocalDateTime wall(CgmReading r) {
        return PredictionReplayEngine.toLdt(r.getDateTimestamp(), zone);
    }

    // -- Twin and its proposals --------------------------------------------------

    private void calibration() {
        Fit fit = fit();
        if (fit == null) {
            System.out.println("-- twin: not fitted (too few readings) --");
            return;
        }
        TwinScales s = fit.result().scales();
        System.out.printf("-- twin: applied=%s, %s; ISF x%.2f, carbs x%.2f, speed x%.2f, EGP x%.2f --%n",
                fit.result().improved(), fit.result().status(), s.isfScale(), s.agScale(), s.tMaxGScale(), s.egpScale());
        if (fit.train() == null) return;

        List<AnchorSample> samples = fit.train().replay(TwinScales.neutral());
        Map<Regime, Integer> regimes = new TreeMap<>();
        samples.forEach(a -> regimes.merge(a.regime(), 1, Integer::sum));
        System.out.printf("train anchors %d, samples by regime %s (day-wide ISF needs %d CORRECTION); val anchors %d%n",
                fit.train().anchorCount(), regimes, new DigitalTwinCalibrator.Config().minCorrectionSamples,
                fit.val().anchorCount());
        data.toggles.setGlycemicEventDetectionEnabled(false);
        Fit unflagged = fit();
        data.toggles.setGlycemicEventDetectionEnabled(true);
        ReliableEventDiagnostics.print(fit.train(), unflagged.train());
        System.out.printf("twin with unexplained moves ignored: applied=%s, %s%n", unflagged.result().improved(),
                unflagged.result().status());
        boolean speed = data.toggles.isTwinAbsorptionSpeedEnabled();
        data.toggles.setTwinAbsorptionSpeedEnabled(false);
        DigitalTwinCalibrator.Result fixedSpeed = fit().result();
        data.toggles.setTwinAbsorptionSpeedEnabled(speed);
        System.out.printf("with twin-absorption-speed-enabled off: applied=%s, %s; ISF x%.2f, carbs x%.2f%n",
                fixedSpeed.improved(), fixedSpeed.status(), fixedSpeed.scales().isfScale(),
                fixedSpeed.scales().agScale());

        System.out.println("window scales" + (fit.result().improved() ? "" : " (never stored: the twin is not applied)")
                + ", needs " + WindowScaleFitter.MIN_EVENTS + " events:");
        List<TwinWindowScale> rows = new ArrayList<>();
        new WindowScaleFitter().fit(fit.train(), fit.val(), s).forEach((w, v) -> {
            System.out.printf("  %-9s corrections %d -> ISF %s; meals %d -> carbs %s%n", w, v.isfEvents(),
                    scale(v.isfScale()), v.agEvents(), scale(v.agScale()));
            rows.add(TwinWindowScale.builder().userId(userId).mealWindow(w).isfScale(v.isfScale())
                    .isfEvents(v.isfEvents()).agScale(v.agScale()).agEvents(v.agEvents())
                    .fittedAt(fit.twin().getFittedAt()).build());
        });
        proposals("proposals now", fit.twin(), fit.rows());
        if (fit.result().improved()) return;
        fit.twin().setApplied(true);
        proposals("HYPOTHETICAL, had this rejected twin been applied", fit.twin(), rows);
    }

    /** Runs the production calibration; what it would store is kept in memory. */
    private Fit fit() {
        UserDigitalTwin[] twin = new UserDigitalTwin[1];
        List<TwinWindowScale> rows = new ArrayList<>();
        UserDigitalTwinRepository twins = mock(UserDigitalTwinRepository.class);
        when(twins.save(any())).thenAnswer(inv -> twin[0] = inv.getArgument(0));
        TwinWindowScaleRepository scales = mock(TwinWindowScaleRepository.class);
        doAnswer(inv -> rows.addAll(inv.getArgument(1))).when(scales).replace(any(), any());
        TwinScaleReset reset = mock(TwinScaleReset.class);
        when(reset.writeIfCurrent(any(), any(), any())).thenAnswer(inv -> {
            inv.<Runnable>getArgument(2).run();
            return true;
        });
        DallaManGutModel gut = new DallaManGutModel();
        DigitalTwinCalibrationService service = new DigitalTwinCalibrationService(data.readings, data.noteRepository,
                mock(UserRepository.class), twins, mock(UserInsulinCurveRepository.class), eventRepository,
                new HovorkaParameterService(data.settingsService, mock(DigitalTwinService.class), data.toggles),
                new HovorkaOdeSolver(gut), gut, new BasalInsulinResolver(), data.prefs, data.settingsService,
                mock(DigitalTwinService.class), data.toggles, reset);
        ReflectionTestUtils.setField(service, "windowScaleRepository", scales);
        // The real calibrator, watched for the sample sources it is given.
        DigitalTwinCalibrator calibrator = spy(new DigitalTwinCalibrator(
                ReflectionTestUtils.<DigitalTwinCalibrator.Config>invokeMethod(service, "calibratorConfig")));
        ReflectionTestUtils.setField(service, "calibratorFactory",
                (Supplier<DigitalTwinCalibrator>) () -> calibrator);

        DigitalTwinCalibrator.Result result = service.calibrateUser(userId);
        if (result == null) return null;
        ArgumentCaptor<PredictionReplayEngine> train = ArgumentCaptor.forClass(PredictionReplayEngine.class);
        ArgumentCaptor<PredictionReplayEngine> val = ArgumentCaptor.forClass(PredictionReplayEngine.class);
        verify(calibrator).calibrate(train.capture(), val.capture());
        return new Fit(result, train.getValue(), val.getValue(), twin[0], rows);
    }

    private void proposals(String label, UserDigitalTwin twin, List<TwinWindowScale> rows) {
        TwinProposalSource source = source(twin, rows);
        Optional<Map<MealWindow, TwinProposalSource.TwinProposal>> proposed = source.propose(userId, data.settings);
        System.out.println(label + ": " + (proposed.isEmpty() ? "none, the twin is not applied"
                : proposed.get().isEmpty() ? "none, no window has a scale" : ""));

        IsfMealWindowProfileService profile = mock(IsfMealWindowProfileService.class);
        when(profile.getProfile(userId)).thenReturn(IsfMealWindowProfileResponse.builder()
                .windows(Arrays.stream(MealWindow.values())
                        .map(w -> IsfMealWindowDTO.builder().mealWindow(w.name()).build()).toList()).build());
        UserDigitalTwinRepository twins = mock(UserDigitalTwinRepository.class);
        when(twins.findByUserId(userId)).thenReturn(Optional.of(twin));
        IsfMealWindowSuggestionDTO card = new IsfMealWindowSuggestionService(profile, data.settingsService, twins,
                mock(IsfMealWindowSuggestionRepository.class), mock(CarbRatioMealWindowProfileService.class),
                data.toggles, mock(CoefficientVerificationRepository.class), source,
                basal(nightHistory(Clock.systemUTC()), source, Clock.systemUTC())).getSuggestion(userId);
        for (IsfMealWindowSuggestionDTO.WindowProposal p : card.getWindows()) {
            if (p.getProposedIsf() == null && p.getProposedGramsPerUnit() == null) continue;
            System.out.printf("  %-9s ISF %.2f -> %s, ratio %s -> %s g/U%n", p.getMealWindow(), p.getCurrentIsf(),
                    p.getProposedIsf() == null ? "same" : p.getProposedIsf(),
                    p.getCurrentGramsPerUnit() == null ? "unset" : String.format("%.1f", p.getCurrentGramsPerUnit()),
                    p.getProposedGramsPerUnit() == null ? "no proposal" : p.getProposedGramsPerUnit());
        }
        System.out.printf("  card shown=%s, suppressed by %s%n", card.isShow(), card.getSuppressReason());
    }

    private TwinProposalSource source(UserDigitalTwin twin, List<TwinWindowScale> rows) {
        UserDigitalTwinRepository twins = mock(UserDigitalTwinRepository.class);
        when(twins.findByUserId(userId)).thenReturn(Optional.ofNullable(twin));
        TwinWindowScaleRepository scales = mock(TwinWindowScaleRepository.class);
        when(scales.findByUserId(userId)).thenReturn(rows);
        return new TwinProposalSource(twins, scales, data.toggles);
    }

    private static String scale(Double v) {
        return v == null ? "none" : String.format("x%.2f", v);
    }

    // -- Nights --------------------------------------------------------------------

    /** Every night with sensor data, and the advice of each morning, as if the app had asked at 10:00. */
    private void nights() {
        LocalDate first = wall(data.cgm.get(0)).toLocalDate();
        LocalDate dataEnd = wall(data.cgm.get(data.cgm.size() - 1)).toLocalDate();
        Map<LocalDate, Night> nights = new TreeMap<>();
        Map<String, Integer> advice = new TreeMap<>();
        for (LocalDate day = first.plusDays(1); !day.isAfter(dataEnd); day = day.plusDays(1)) {
            Clock morning = morningAfter(day.minusDays(1));
            Night night = night(morning);
            assertEquals(day.minusDays(1), night.date());
            nights.put(night.date(), night);
            advice.merge(describe(basal(nightHistory(morning), source(null, List.of()), morning)
                    .getSuggestion(userId)), 1, Integer::sum);
        }
        System.out.printf("-- nights %s to %s: %d, usable %d %s --%n", first, dataEnd, nights.size(),
                nights.values().stream().filter(Night::clean).count(), verdicts(nights));
        Map<String, Integer> blockers = new TreeMap<>();
        Map<String, Integer> sets = new TreeMap<>();
        for (Night n : nights.values()) {
            List<String> codes = n.result().blockers().stream().map(BasalNightWindow.Blocker::code).sorted().toList();
            codes.forEach(b -> blockers.merge(b, 1, Integer::sum));
            if (!codes.isEmpty()) sets.merge(String.join("+", codes), 1, Integer::sum);
        }
        System.out.printf("rejected by code %s%n  by combination %s%n  clean span but no verdict %d; nights with a low %d%n",
                blockers, sets, nights.values().stream()
                        .filter(n -> n.result().span().isPresent() && !n.clean()).count(),
                nights.values().stream().filter(n -> n.result().lowSeen()).count());

        data.toggles.setGlycemicEventDetectionEnabled(false);
        Map<LocalDate, Night> unflagged = new TreeMap<>();
        nights.keySet().forEach(d -> unflagged.put(d, night(morningAfter(d))));
        data.toggles.setGlycemicEventDetectionEnabled(true);
        System.out.printf("  with unexplained moves ignored: usable %d %s%n",
                unflagged.values().stream().filter(Night::clean).count(), verdicts(unflagged));
        System.out.println("advice by morning, with no twin proposals (mornings): " + advice);
        System.out.println("advice now: " + describe(basal(nightHistory(Clock.systemUTC()), source(null, List.of()),
                Clock.systemUTC()).getSuggestion(userId)));
    }

    private Clock morningAfter(LocalDate night) {
        return Clock.fixed(night.plusDays(1).atTime(10, 0).atZone(zone).toInstant(), ZoneOffset.UTC);
    }

    /** The last finished night at {@code clock}. */
    private Night night(Clock clock) {
        return nightHistory(clock).load(userId, data.settings).nights().get(0);
    }

    private static Map<Verdict, Integer> verdicts(Map<LocalDate, Night> nights) {
        Map<Verdict, Integer> out = new TreeMap<>();
        nights.values().stream().filter(Night::clean).forEach(n -> out.merge(n.result().verdict(), 1, Integer::sum));
        return out;
    }

    private static String describe(BasalSuggestionDTO s) {
        return String.format("%s agreeing=%d verdict=%s change=%s", s.stage(), s.cleanNights(), s.verdict(),
                s.proposedUnits() == null ? "none" : s.currentUnits() + "->" + s.proposedUnits() + " U");
    }

    private BasalNightHistory nightHistory(Clock clock) {
        // No account may have illness periods (a warning is printed otherwise).
        SickProfileService sick = mock(SickProfileService.class);
        when(sick.profile(any(), any())).thenReturn(SickProfile.EMPTY);
        BasalNightHistory history = new BasalNightHistory(data.readings, data.noteRepository, eventRepository,
                data.prefs, sick, new NoteToCarbsEntryMapper(data.toggles, new ObjectMapper()), data.toggles);
        ReflectionTestUtils.setField(history, "clock", clock);
        return history;
    }

    private BasalSuggestionService basal(BasalNightHistory history, TwinProposalSource source, Clock clock) {
        BasalSuggestionService service = new BasalSuggestionService(history, data.settingsService, source,
                mock(BasalSuggestionStateRepository.class),
                mock(CoefficientVerificationRepository.class), data.toggles);
        ReflectionTestUtils.setField(service, "clock", clock);
        return service;
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
