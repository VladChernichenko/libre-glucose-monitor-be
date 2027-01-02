package che.glucosemonitorbe.assistant.snapshot;

import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.empirical.EmpiricalTwinEngine;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.service.CgmArtifactFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How far ahead this user's forecast has been right: the last horizon up to which every horizon's hit
 * rate over {@link HitRateService#WINDOW} is above the minimum. Scored from the frozen snapshots against
 * the CGM, with the same hit rule and reading tolerance as {@link SnapshotCheckScheduler}.
 */
@Slf4j
@Service
public class HorizonAccuracyService {

    static final int[] HORIZONS_MIN = {30, 60, 90, 120, 180, 240};
    private static final Duration CACHE_FOR = Duration.ofMinutes(10);
    private static final double MGDL_PER_MMOL = GlucoseConversion.MGDL_PER_MMOL;

    private final ForecastSnapshotRepository snapshots;
    private final CgmReadingRepository readings;
    private final ObjectMapper objectMapper;
    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(int minutes, Instant at) {}

    public HorizonAccuracyService(ForecastSnapshotRepository snapshots, CgmReadingRepository readings,
                                  ObjectMapper objectMapper) {
        this.snapshots = snapshots;
        this.readings = readings;
        this.objectMapper = objectMapper;
    }

    /** @return the reliable horizon in minutes; 0 when not even the first one is. */
    public int reliableMinutes(UUID userId, Instant now, double minHitRate, int minChecks) {
        Cached c = cache.get(userId);
        if (c != null && now.isBefore(c.at().plus(CACHE_FOR))) return c.minutes();
        int minutes = compute(userId, now, minHitRate, minChecks);
        cache.put(userId, new Cached(minutes, now));
        return minutes;
    }

    private int compute(UUID userId, Instant now, double minHitRate, int minChecks) {
        Instant since = now.minus(HitRateService.WINDOW);
        List<ForecastSnapshot> all = snapshots.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(userId, since);
        if (all.isEmpty()) return 0;
        NavigableMap<Long, Double> cgm = new TreeMap<>();
        for (CgmReading r : CgmArtifactFilter.clean(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                userId, since.toEpochMilli(), now.toEpochMilli()))) {
            if (r.getSgv() != null && r.getDateTimestamp() != null) {
                cgm.put(r.getDateTimestamp(), r.getSgv() / MGDL_PER_MMOL);
            }
        }
        int[] hits = new int[HORIZONS_MIN.length];
        int[] checks = new int[HORIZONS_MIN.length];
        for (ForecastSnapshot s : all) {
            JsonNode points = read(s);
            if (points == null) continue;
            for (int i = 0; i < HORIZONS_MIN.length; i++) {
                Instant target = s.getMadeAt().plus(Duration.ofMinutes(HORIZONS_MIN[i]));
                if (now.isBefore(target.plus(SnapshotCheckScheduler.TOLERANCE))) continue;
                Double predicted = predictedAt(points, HORIZONS_MIN[i]);
                Double actual = nearest(cgm, target);
                if (predicted == null || actual == null) continue;
                checks[i]++;
                if (EmpiricalTwinEngine.isHit(predicted, actual)) hits[i]++;
            }
        }
        int reliable = 0;
        for (int i = 0; i < HORIZONS_MIN.length; i++) {
            if (checks[i] < Math.max(1, minChecks) || (double) hits[i] / checks[i] <= minHitRate) break;
            reliable = HORIZONS_MIN[i];
        }
        return reliable;
    }

    private JsonNode read(ForecastSnapshot s) {
        try {
            return objectMapper.readTree(s.getPoints());
        } catch (JsonProcessingException e) {
            log.warn("Unreadable forecast snapshot {}: {}", s.getId(), e.getMessage());
            return null;
        }
    }

    private static Double predictedAt(JsonNode points, int minute) {
        for (JsonNode p : points) {
            if (p.path("minute").asInt(-1) == minute && p.hasNonNull("mmol")) return p.get("mmol").asDouble();
        }
        return null;
    }

    private static Double nearest(NavigableMap<Long, Double> cgm, Instant target) {
        long t = target.toEpochMilli();
        long tolerance = SnapshotCheckScheduler.TOLERANCE.toMillis();
        Map.Entry<Long, Double> before = cgm.floorEntry(t);
        Map.Entry<Long, Double> after = cgm.ceilingEntry(t);
        Map.Entry<Long, Double> best = before;
        if (best == null || (after != null && after.getKey() - t < t - best.getKey())) best = after;
        return best != null && Math.abs(best.getKey() - t) <= tolerance ? best.getValue() : null;
    }
}
