package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshot;
import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationEvaluator;
import che.glucosemonitorbe.coefficients.ReplayInput;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.Verdict;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the coefficient-verification thresholds over the local history, before the feature is switched
 * on: the real {@link CoefficientVerificationEvaluator} and {@code replayPath} judge, for every day the
 * current coefficients could have replaced a neighbouring set, what it would have found. Also reports
 * how far a replay with the current set is from the forecast frozen at the time (spec: ≤ 0.3 mmol/L).
 *
 * <p>Off by default. Run with
 * {@code COEFFICIENT_VERIFICATION_BACKTEST=1 ./gradlew test --rerun --tests '*CoefficientVerificationBacktestTest' -i}
 * ({@code DATABASE_URL}, {@code DB_USERNAME}, {@code DB_PASSWORD} as for the app; {@code BACKTEST_USER}
 * limits it to one account). The session is read-only; only aggregates are printed, accounts by number.
 * The evaluator's hypo guard is given no hypos: only the forecast thresholds are tried.</p>
 */
@EnabledIfEnvironmentVariable(named = "COEFFICIENT_VERIFICATION_BACKTEST", matches = "1")
class CoefficientVerificationBacktestTest {

    private static final int VERIFICATION_DAYS = 3;
    /** The evaluator's cap on a verification short of data. */
    private static final int MAX_DAYS = 7;
    private static final double REPRODUCTION_TARGET = 0.3;
    /** {name, ISF factor, ratio factor}: the neighbouring set the current one is compared with. */
    private static final Object[][] NEIGHBOURS = {
            {"ISF +20%", 1.2, 1.0}, {"ISF -20%", 0.8, 1.0}, {"ratio +20%", 1.0, 1.2}, {"ratio -20%", 1.0, 0.8}};

    @Test
    void verdictsAndReproductionOnLocalHistory() throws Exception {
        String url = env("DATABASE_URL", "jdbc:postgresql://localhost:5432/glucose_monitor");
        String only = env("BACKTEST_USER", null);
        try (Connection c = DriverManager.getConnection(url, env("DB_USERNAME", "glucose_monitor_user"),
                env("DB_PASSWORD", "glucose"))) {
            try (Statement s = c.createStatement()) {
                s.execute("set default_transaction_read_only = on");
                ResultSet rs = s.executeQuery("show transaction_read_only");
                rs.next();
                assertEquals("on", rs.getString(1), "the session must be read-only");
            }
            Map<String, UUID> accounts = CoefficientBacktestData.accounts(c, only);
            System.out.printf("%naccounts with forecast snapshots: %d%n", accounts.size());
            int number = 0;
            for (Map.Entry<String, UUID> a : accounts.entrySet()) {
                System.out.printf("%n######## account %d%n", ++number);
                run(CoefficientBacktestData.load(c, a.getValue(), a.getKey()));
            }
        }
    }

    private static void run(CoefficientBacktestData data) throws Exception {
        UserSettingsDTO current = data.settings;
        CoefficientSet stored = CoefficientSet.of(current);
        System.out.printf("engine=%s, coefficients set: isfOverrides=%s csf=%s%n", current.getPredictionEngine(),
                stored.hasUnsetIsfWindow() ? "some unset" : "all",
                current.getCsfBreakfast() == null || current.getCsfLunch() == null
                        || current.getCsfDinner() == null || current.getCsfNight() == null ? "some unset" : "all");
        data.notModelled().forEach(w -> System.out.println("WARNING not modelled: " + w));

        reproduction(data);
        CoefficientReplayDiagnostics.print(data);

        List<ForecastSnapshot> snapshots = data.includedSnapshots();
        if (snapshots.isEmpty()) return;
        TreeSet<LocalDate> days = new TreeSet<>();
        snapshots.forEach(s -> days.add(serverTime(s).toLocalDate()));
        LocalDate last = days.last();
        List<LocalDateTime> acceptances = days.stream()
                .filter(d -> !d.plusDays(VERIFICATION_DAYS).isAfter(last))
                .map(LocalDate::atStartOfDay).toList();
        System.out.printf("%n-- verdicts: previous = current set, applied = neighbour; %d acceptance days "
                + "(each with >= %d days of history after it) --%n", acceptances.size(), VERIFICATION_DAYS);

        LocalDateTime newest = serverTime(snapshots.get(snapshots.size() - 1));
        CoefficientVerificationEvaluator evaluator = data.evaluator();
        PredictionEngine own = current.getPredictionEngine();
        List<PredictionEngine> engines = own == null || own == PredictionEngine.HOVORKA
                ? Collections.singletonList(own) : List.of(own, PredictionEngine.HOVORKA);
        for (PredictionEngine engine : engines) {
            current.setPredictionEngine(engine);
            System.out.println("engine " + engine + (engine == own ? " (the account's own)" : " (for comparison)"));
            report(evaluator, data.userId, acceptances, newest, "A/A", stored, stored);
            for (Object[] n : NEIGHBOURS) {
                report(evaluator, data.userId, acceptances, newest, (String) n[0], stored,
                        neighbour(current, (double) n[1], (double) n[2]));
            }
        }
        current.setPredictionEngine(own);
    }

    /** ISF scaled with the ratio kept, or the ratio scaled with the ISF kept, in every window. */
    private static CoefficientSet neighbour(UserSettingsDTO current, double isfK, double ratioK) {
        UserSettingsDTO s = current.withSickProfile(current.getSickProfile());
        if (isfK != 1.0) {
            s.setIsfBreakfast(times(current.getWindowIsf(MealWindow.BREAKFAST), isfK));
            s.setIsfLunch(times(current.getWindowIsf(MealWindow.LUNCH), isfK));
            s.setIsfDinner(times(current.getWindowIsf(MealWindow.DINNER), isfK));
            s.setIsfNight(times(current.getWindowIsf(MealWindow.NIGHT), isfK));
        }
        s.setCsfBreakfast(times(current.getCsfBreakfast(), isfK / ratioK));
        s.setCsfLunch(times(current.getCsfLunch(), isfK / ratioK));
        s.setCsfDinner(times(current.getCsfDinner(), isfK / ratioK));
        s.setCsfNight(times(current.getCsfNight(), isfK / ratioK));
        return CoefficientSet.of(s);
    }

    private static void report(CoefficientVerificationEvaluator evaluator, UUID userId,
                               List<LocalDateTime> acceptances, LocalDateTime newest, String label,
                               CoefficientSet previous, CoefficientSet applied) {
        Map<Verdict, Integer> verdicts = new TreeMap<>();
        List<Double> pairs = new ArrayList<>();
        List<Double> growth = new ArrayList<>();
        // Short of data only because the history ends before the 7-day cap: no verdict either way.
        int censored = 0;
        for (LocalDateTime accepted : acceptances) {
            CoefficientVerification v = CoefficientVerification.builder()
                    .id(UUID.randomUUID()).userId(userId).acceptedAt(accepted)
                    .verifiedUntil(accepted.plusDays(VERIFICATION_DAYS))
                    .previous(previous).applied(applied).status(Status.RUNNING).build();
            // As the hourly job: each call at the due time judges, or extends a day and returns.
            while (v.getVerdict() == null) {
                evaluator.evaluate(v, v.getVerifiedUntil());
            }
            if (v.getVerdict() == Verdict.NOT_ENOUGH_DATA && accepted.plusDays(MAX_DAYS).isAfter(newest)) {
                censored++;
            } else {
                verdicts.merge(v.getVerdict(), 1, Integer::sum);
            }
            pairs.add((double) v.getComparedPairs());
            if (v.getErrorOldMmol() != null) growth.add(v.getErrorNewMmol() - v.getErrorOldMmol());
            if (label.equals("A/A")) assertEquals(0, v.getComparedPairs(), "identical sets must give no pairs");
        }
        Collections.sort(growth);
        System.out.printf("%-11s verdicts=%s censored=%d pairs median=%.0f max=%.0f%s%n", label, verdicts, censored,
                median(pairs), pairs.stream().mapToDouble(d -> d).max().orElse(0),
                growth.isEmpty() ? "" : String.format(" errorNew-errorOld median=%+.2f range %+.2f..%+.2f",
                        median(growth), growth.get(0), growth.get(growth.size() - 1)));
    }

    /** Skip reasons, and |replay with the current set - frozen forecast| at +60/+120. */
    private static void reproduction(CoefficientBacktestData data) throws Exception {
        GlucoseCalculationsService calculations = data.calculations;
        Map<String, Integer> skipped = new TreeMap<>();
        Map<String, List<Double>> diffs = new TreeMap<>();
        int used = 0, createdLater = 0, withFact = 0;
        ObjectMapper json = new ObjectMapper();
        LocalDateTime newest = data.includedSnapshots().stream()
                .map(CoefficientVerificationBacktestTest::serverTime).max(LocalDateTime::compareTo).orElse(null);
        for (ForecastSnapshot s : data.snapshots) {
            Note anchor = data.note(s.getNoteId());
            if (anchor != null && anchor.getCreatedAt() != null
                    && anchor.getCreatedAt().isAfter(serverTime(s))) createdLater++;
            LocalDateTime at = data.wallTime(s);
            String reason = null;
            if (s.isExcluded()) reason = "excluded from scoring";
            else if (s.getStartGlucose() == null || !(s.getStartGlucose() > 0)) reason = "no starting glucose";
            else if (anchor == null) reason = "anchor note gone";
            else if (anchor.getCreatedAt() != null && anchor.getCreatedAt().isAfter(
                    serverTime(s).plus(GlucoseCalculationsService.REPLAY_CREATED_AT_SLACK))) {
                reason = "anchor created_at later than madeAt + slack";
            } else if (anchor.getTimestamp() != null && anchor.getTimestamp().isAfter(at)) {
                reason = "anchor timed after madeAt";
            }
            if (reason != null) {
                skipped.merge(reason, 1, Integer::sum);
                continue;
            }
            // Replayed with the engine that froze it, whatever the account uses now.
            UserSettingsDTO then = data.settings.withSickProfile(data.settings.getSickProfile());
            then.setPredictionEngine(PredictionEngine.valueOf(s.getEngine().toUpperCase()));
            List<PredictionPointDTO> path;
            try {
                path = calculations.replayPath(new ReplayInput(data.userId, data.username, at, s.getMadeAt(),
                        s.getStartGlucose(), then));
            } catch (RuntimeException e) {
                skipped.merge("replay failed: " + e.getClass().getSimpleName(), 1, Integer::sum);
                continue;
            }
            used++;
            if (s.getCheck60Actual() != null || s.getCheck120Actual() != null) withFact++;
            JsonNode frozen = json.readTree(s.getPoints());
            boolean recent = serverTime(s).isAfter(newest.minusDays(7));
            boolean untouched = data.inputsUntouched(s, at);
            for (int minutes : new int[]{60, 120}) {
                Double replayed = valueAt(path, at.plusMinutes(minutes));
                for (JsonNode p : frozen) {
                    if (p.path("minute").asInt() != minutes) continue;
                    // A frozen point the replay has nothing for is a mismatch, not an agreement.
                    double d = replayed == null ? Double.POSITIVE_INFINITY
                            : Math.abs(replayed - p.path("mmol").asDouble());
                    add(diffs, "all          +" + minutes, d);
                    if (recent) add(diffs, "last 7 days  +" + minutes, d);
                    if (untouched) add(diffs, "unedited     +" + minutes, d);
                }
            }
        }
        System.out.printf("snapshots %d: used %d (of them %d with a fact at +60 or +120), skipped %s; "
                        + "anchors with created_at later than madeAt (any amount): %d%n",
                data.snapshots.size(), used, withFact, skipped, createdLater);
        System.out.println("-- |replay(current set, the snapshot's engine) - frozen| mmol/L; unedited = no note or "
                + "settings change since --");
        diffs.forEach((label, d) -> {
            Collections.sort(d);
            System.out.printf("%-18s n=%d median=%.2f max=%.2f over %.1f: %d%n", label, d.size(), median(d),
                    d.get(d.size() - 1), REPRODUCTION_TARGET,
                    d.stream().filter(x -> x > REPRODUCTION_TARGET).count());
        });
    }

    private static void add(Map<String, List<Double>> into, String key, double value) {
        into.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
    }

    private static Double valueAt(List<PredictionPointDTO> path, LocalDateTime time) {
        for (PredictionPointDTO p : path) {
            if (time.equals(p.getTimestamp())) return value(p);
        }
        return null;
    }

    /** As the evaluator reads a point: unrounded where the engine gives it. */
    static Double value(PredictionPointDTO p) {
        return p.getRawPredictedGlucose() != null ? p.getRawPredictedGlucose() : p.getPredictedGlucose();
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) return 0;
        List<Double> v = values.stream().sorted().toList();
        int n = v.size();
        return n % 2 == 1 ? v.get(n / 2) : (v.get(n / 2 - 1) + v.get(n / 2)) / 2;
    }

    private static LocalDateTime serverTime(ForecastSnapshot s) {
        return LocalDateTime.ofInstant(s.getMadeAt(), ZoneId.systemDefault());
    }

    private static Double times(Double v, double k) {
        return v == null ? null : v * k;
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
