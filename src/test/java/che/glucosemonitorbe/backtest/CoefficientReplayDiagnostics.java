package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshot;
import che.glucosemonitorbe.coefficients.ReplayInput;
import che.glucosemonitorbe.domain.PredictionEngine;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Why a replay differs from the frozen forecast. Two questions, answered apart: does {@code replayPath}
 * compute what the live call computes from the same inputs, and were the inputs at the freeze the
 * ones a replay sees now. Prints counts only.
 */
final class CoefficientReplayDiagnostics {

    private static final double OFF = 0.3;
    private static final int REPLAY_MINUTES = 240;
    /** RMS over all points under which a counterfactual replay counts as reproducing the frozen forecast. */
    private static final double REPRODUCES = 0.1;

    private final CoefficientBacktestData data;
    /** group -> {snapshots, off by more than OFF at +60 or +120} */
    private final Map<String, int[]> groups = new TreeMap<>();
    private final Map<String, Integer> causes = new TreeMap<>();
    private int compared, liveDiffers, firstPointOff;
    private double liveMax;

    private CoefficientReplayDiagnostics(CoefficientBacktestData data) {
        this.data = data;
    }

    static void print(CoefficientBacktestData data) throws Exception {
        CoefficientReplayDiagnostics d = new CoefficientReplayDiagnostics(data);
        ObjectMapper json = new ObjectMapper();
        for (ForecastSnapshot s : data.includedSnapshots()) {
            if (data.note(s.getNoteId()) != null && s.getStartGlucose() != null && s.getStartGlucose() > 0) {
                d.examine(s, json.readTree(s.getPoints()));
            }
        }
        System.out.printf("-- why replay differs: %d snapshots --%n", d.compared);
        System.out.printf("replayPath vs the live call on the same inputs: %d differ by > 0.05, max %.3f mmol/L%n",
                d.liveDiffers, d.liveMax);
        System.out.printf("first frozen point off by > %.1f: %d%n", OFF, d.firstPointOff);
        d.groups.forEach((k, v) -> System.out.printf("  %-44s n=%3d off=%3d%n", k, v[0], v[1]));
        System.out.println("cause of those off by > " + OFF + " at +60/+120, first that applies: " + d.causes);
    }

    private void examine(ForecastSnapshot s, JsonNode frozen) {
        LocalDateTime at = data.wallTime(s);
        UserSettingsDTO then = data.settings.withSickProfile(data.settings.getSickProfile());
        then.setPredictionEngine(PredictionEngine.valueOf(s.getEngine().toUpperCase()));
        Map<LocalDateTime, Double> replay = replay(s, at, then);
        compared++;

        Map<LocalDateTime, Double> live = liveAsOf(s, at, then);
        // No points, or not the same ones, is a mismatch: there is nothing that agreed.
        double gap = replay.isEmpty() || !replay.keySet().equals(live.keySet()) ? Double.POSITIVE_INFINITY : 0;
        for (Map.Entry<LocalDateTime, Double> p : replay.entrySet()) {
            Double l = live.get(p.getKey());
            if (l != null) gap = Math.max(gap, Math.abs(l - p.getValue()));
        }
        liveMax = Math.max(liveMax, gap);
        if (gap > 0.05) liveDiffers++;

        boolean off = off(replay, at, frozen);
        JsonNode first = frozen.get(0);
        Double firstReplayed = first == null ? null : replay.get(at.plusMinutes(first.path("minute").asInt()));
        if (firstReplayed != null && Math.abs(firstReplayed - first.path("mmol").asDouble()) > OFF) firstPointOff++;

        boolean sameEngine = s.getEngine().equalsIgnoreCase(String.valueOf(data.settings.getPredictionEngine()));
        group("engine " + s.getEngine().toLowerCase() + (sameEngine ? " (still used)" : " (no longer used)"), off);
        String version = data.modelVersion(s);
        group("modelVersion " + (version == null ? "none (as now)" : version.startsWith("twin@")
                ? "twin fit (no twin applies now)" : version), off);
        long days = Duration.between(s.getMadeAt(), Instant.now()).toDays();
        group("age " + (days < 1 ? "a: < 1 day" : days < 3 ? "b: 1-3 days" : days < 7 ? "c: 3-7 days" : "d: > 7 days"), off);
        OptionalDouble trend = data.freshness().trendAt(data.userId, s.getMadeAt());
        group("CGM trend in replay " + (trend.isPresent() ? "known" : "unknown"), off);
        boolean lateCgm = data.withCgmStoredBy(s.getMadeAt(),
                () -> !data.freshness().trendAt(data.userId, s.getMadeAt()).equals(trend));
        group("CGM trend " + (lateCgm ? "uses readings stored after the freeze" : "as stored at the freeze"), off);
        group("notes " + (data.notesEditedAfter(s, at) ? "edited after" : "not edited after"), off);
        group("notes " + (data.notesAddedAfter(s, at) ? "added after (timed before)" : "none added after"), off);
        boolean deleted = data.noteDeletedWithin(s, Duration.ofMinutes(10));
        group("notes " + (deleted ? "one deleted within 10 min after" : "none deleted within 10 min"), off);

        if (off) causes.merge(cause(s, at, then, frozen, deleted), 1, Integer::sum);
    }

    private String cause(ForecastSnapshot s, LocalDateTime at, UserSettingsDTO then, JsonNode frozen,
                         boolean deleted) {
        // Frozen with no stored time zone: its wall clock was UTC, hours away from the notes'.
        LocalDateTime utc = LocalDateTime.ofInstant(s.getMadeAt(), ZoneOffset.UTC);
        if (!utc.equals(at) && rms(replay(s, utc, then), utc, frozen) <= REPRODUCES) {
            return "frozen on a UTC wall clock (no time zone stored yet)";
        }
        if (data.withCgmStoredBy(s.getMadeAt(), () -> rms(replay(s, at, then), at, frozen) <= REPRODUCES)) {
            return "CGM readings stored after the freeze";
        }
        if (deleted) return "a note deleted right after (cannot be replayed)";
        return "not determined (model or settings since, or other)";
    }

    private Map<LocalDateTime, Double> replay(ForecastSnapshot s, LocalDateTime at, UserSettingsDTO settings) {
        return byTime(data.calculations.replayPath(new ReplayInput(data.userId, data.username, at, s.getMadeAt(),
                s.getStartGlucose(), settings)));
    }

    /**
     * The live dashboard calculation with the clock at {@code at}: notes entered later are removed by
     * hand and the "fresh" CGM trend is the one at the snapshot's instant.
     */
    private Map<LocalDateTime, Double> liveAsOf(ForecastSnapshot s, LocalDateTime at, UserSettingsDTO then) {
        CgmFreshnessService real = data.freshness();
        CgmFreshnessService asOf = mock(CgmFreshnessService.class);
        when(asOf.freshTrendMmolPerMin(any(), any())).thenAnswer(i -> real.trendAt(data.userId, s.getMadeAt()));
        when(asOf.freshRecentTrendMmolPerMin(any(), any()))
                .thenAnswer(i -> real.recentTrendAt(data.userId, s.getMadeAt()));
        return data.withLive(s.getMadeAt(), then, asOf, () -> byTime(data.calculations.calculateGlucoseData(
                GlucoseCalculationsRequest.builder().userId(data.username).currentGlucose(s.getStartGlucose())
                        .clientTimeInfo(ClientTimeInfo.builder().timestamp(at.toString()).build())
                        .build()).getPredictionPath().stream()
                // The live path can run past 4 h; a replay is cut there.
                .filter(p -> !p.getTimestamp().isAfter(at.plusMinutes(REPLAY_MINUTES)))
                .toList()));
    }

    private static Map<LocalDateTime, Double> byTime(List<PredictionPointDTO> path) {
        Map<LocalDateTime, Double> out = new HashMap<>();
        path.forEach(p -> out.put(p.getTimestamp(), CoefficientVerificationBacktestTest.value(p)));
        return out;
    }

    private static boolean off(Map<LocalDateTime, Double> path, LocalDateTime at, JsonNode frozen) {
        for (JsonNode p : frozen) {
            int minute = p.path("minute").asInt();
            Double v = path.get(at.plusMinutes(minute));
            if ((minute == 60 || minute == 120) && (v == null || Math.abs(v - p.path("mmol").asDouble()) > OFF)) {
                return true;
            }
        }
        return false;
    }

    private static double rms(Map<LocalDateTime, Double> path, LocalDateTime at, JsonNode frozen) {
        List<Double> squares = new ArrayList<>();
        for (JsonNode p : frozen) {
            Double v = path.get(at.plusMinutes(p.path("minute").asInt()));
            if (v == null) return Double.POSITIVE_INFINITY;
            squares.add(Math.pow(v - p.path("mmol").asDouble(), 2));
        }
        return squares.isEmpty() ? Double.POSITIVE_INFINITY
                : Math.sqrt(squares.stream().mapToDouble(d -> d).average().orElse(0));
    }

    private void group(String key, boolean off) {
        int[] counts = groups.computeIfAbsent(key, k -> new int[2]);
        counts[0]++;
        if (off) counts[1]++;
    }
}
