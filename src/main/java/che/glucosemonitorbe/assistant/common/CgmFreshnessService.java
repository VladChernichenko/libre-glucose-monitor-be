package che.glucosemonitorbe.assistant.common;

import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Decides whether a user's newest stored CGM reading may be presented as "current". A reading is
 * fresh when it is at most {@link #MAX_AGE} old and LibreLinkUp upstream is not reported down.
 * Users with no LibreLinkUp configured (e.g. Nightscout) have a CLOSED upstream breaker, so the
 * upstream check never blocks them.
 */
@Service
@RequiredArgsConstructor
public class CgmFreshnessService {

    public static final Duration MAX_AGE = Duration.ofMinutes(15);
    /** How far back from the newest reading the trend's other reading is looked for. */
    static final Duration TREND_WINDOW = Duration.ofMinutes(15);
    /** How far from the {@link #TREND_WINDOW} mark that other reading may be. */
    static final Duration TREND_TOLERANCE = Duration.ofMinutes(5);
    /** How far back from the newest reading the recent slope's other reading is looked for. */
    static final Duration RECENT_TREND_WINDOW = Duration.ofMinutes(5);
    /**
     * How far from the {@link #RECENT_TREND_WINDOW} mark that other reading may be: the two readings
     * are 3 to 7 minutes apart. Closer readings make the slope mostly sensor noise.
     */
    static final Duration RECENT_TREND_TOLERANCE = Duration.ofMinutes(2);
    /**
     * A reading stored at most this long after its own time came from a sync, so its stored time tells when
     * it became known. A late sync fills in up to 12 h (LibreLinkUp) or about 17 h (Nightscout, 200 entries).
     * One stored later still was imported, and its stored time says nothing about the past.
     */
    static final Duration MAX_SYNC_DELAY = Duration.ofHours(24);
    private static final double MGDL_PER_MMOL = GlucoseConversion.MGDL_PER_MMOL;

    private final CgmReadingRepository readingRepository;
    private final LibreLinkUpSyncService libreLinkUpSyncService;

    /** {@code now} is an absolute instant; the reading's epoch-ms is compared to it directly, so the JVM zone is irrelevant. */
    public Optional<CgmReadingDTO> freshReading(UUID userId, Instant now) {
        return freshNewest(userId, now).map(r -> new CgmReadingDTO(r.getSgv() / MGDL_PER_MMOL,
                LocalDateTime.ofInstant(Instant.ofEpochMilli(r.getDateTimestamp()), ZoneOffset.UTC),
                r.getTrend(), r.getDirection()));
    }

    /**
     * The current rate of change of the user's CGM [mmol/L per minute], from stored readings.
     *
     * <p>The newest reading must be fresh, exactly as {@link #freshReading} defines it. The other
     * end of the slope is the stored reading nearest to {@link #TREND_WINDOW} before the newest one,
     * no further than {@link #TREND_TOLERANCE} from that mark; rows without a value or a timestamp
     * are ignored. The trend is the glucose difference divided by the real time between the two
     * readings, taken from their epoch-ms timestamps, so the JVM zone is irrelevant.</p>
     *
     * <p>Empty when either reading is missing. The value is not clamped here:
     * {@code InterstitialLagModel.plasmaFromSensor} limits the trend it uses.</p>
     */
    public OptionalDouble freshTrendMmolPerMin(UUID userId, Instant now) {
        return freshSlope(userId, now, TREND_WINDOW, TREND_TOLERANCE);
    }

    /**
     * The rate of change over the last few minutes [mmol/L per minute]: as
     * {@link #freshTrendMmolPerMin}, with the other reading nearest to {@link #RECENT_TREND_WINDOW}
     * before the newest one, no further than {@link #RECENT_TREND_TOLERANCE} from that mark. It shows
     * a rise that has already levelled off, which the 15-minute trend still reports at its earlier
     * rate. Empty when either reading is missing.
     */
    public OptionalDouble freshRecentTrendMmolPerMin(UUID userId, Instant now) {
        return freshSlope(userId, now, RECENT_TREND_WINDOW, RECENT_TREND_TOLERANCE);
    }

    /**
     * {@link #freshTrendMmolPerMin} as it was at the past instant {@code at}: no reading after
     * {@code at} is used, and the newest one before it must be at most {@link #MAX_AGE} older. Whether
     * LibreLinkUp is reachable today is not asked, since it says nothing about then.
     *
     * <p>Neither end of the slope may be a reading that a sync brought in only after {@code at}: a
     * forecast made then could not have used it. That leaves an older pair, or no trend, as it did then.
     * A reading counts as known at its own time when it has no stored time, or was stored more than
     * {@link #MAX_SYNC_DELAY} after it (imported history).</p>
     */
    public OptionalDouble trendAt(UUID userId, Instant at) {
        return slopeAt(userId, at, TREND_WINDOW, TREND_TOLERANCE);
    }

    /** {@link #freshRecentTrendMmolPerMin} as it was at the past instant {@code at}, by the rules of {@link #trendAt}. */
    public OptionalDouble recentTrendAt(UUID userId, Instant at) {
        return slopeAt(userId, at, RECENT_TREND_WINDOW, RECENT_TREND_TOLERANCE);
    }

    private OptionalDouble slopeAt(UUID userId, Instant at, Duration window, Duration tolerance) {
        CgmReading newest = null;
        for (CgmReading r : readingRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                userId, at.minus(MAX_AGE).toEpochMilli(), at.toEpochMilli())) {
            if (r.getSgv() != null && r.getDateTimestamp() != null && knownAt(r, at)) {
                newest = r;
            }
        }
        return newest == null ? OptionalDouble.empty() : slopeBackFrom(userId, newest, window, tolerance, r -> knownAt(r, at));
    }

    /** Whether {@code r}, timed at or before {@code at}, had been stored by then; see {@link #trendAt}. */
    private static boolean knownAt(CgmReading r, Instant at) {
        Instant storedAt = r.getCreatedAt();
        return storedAt == null || !storedAt.isAfter(at)
                || storedAt.isAfter(Instant.ofEpochMilli(r.getDateTimestamp()).plus(MAX_SYNC_DELAY));
    }

    private OptionalDouble freshSlope(UUID userId, Instant now, Duration window, Duration tolerance) {
        Optional<CgmReading> fresh = freshNewest(userId, now);
        return fresh.isEmpty() ? OptionalDouble.empty() : slopeBackFrom(userId, fresh.get(), window, tolerance, r -> true);
    }

    /** Slope from {@code newest} back to the {@code usable} stored reading nearest {@code window} before it. */
    private OptionalDouble slopeBackFrom(UUID userId, CgmReading newest, Duration window, Duration tolerance,
                                         Predicate<CgmReading> usable) {
        long targetMs = newest.getDateTimestamp() - window.toMillis();
        long toleranceMs = tolerance.toMillis();
        CgmReading earlier = null;
        for (CgmReading r : readingRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                userId, targetMs - toleranceMs, targetMs + toleranceMs)) {
            if (r.getSgv() == null || r.getDateTimestamp() == null || !usable.test(r)) {
                continue;
            }
            if (earlier == null
                    || Math.abs(r.getDateTimestamp() - targetMs) < Math.abs(earlier.getDateTimestamp() - targetMs)) {
                earlier = r;
            }
        }
        if (earlier == null) {
            return OptionalDouble.empty();
        }
        // The tolerance is below the window, so the two readings are never at the same time.
        double minutes = (newest.getDateTimestamp() - earlier.getDateTimestamp()) / 60_000.0;
        return OptionalDouble.of((newest.getSgv() - earlier.getSgv()) / MGDL_PER_MMOL / minutes);
    }

    /**
     * The lowest stored reading [mmol/L] in the {@code lookback} before the fresh newest reading,
     * that reading included. Empty when the newest reading is not fresh (as {@link #freshReading}
     * defines it) or no reading in the window has a value.
     */
    public OptionalDouble recentLowMmol(UUID userId, Instant now, Duration lookback) {
        Optional<CgmReading> fresh = freshNewest(userId, now);
        if (fresh.isEmpty()) {
            return OptionalDouble.empty();
        }
        long newestMs = fresh.get().getDateTimestamp();
        return readingRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                        userId, newestMs - lookback.toMillis(), newestMs).stream()
                .filter(r -> r.getSgv() != null && r.getDateTimestamp() != null)
                .mapToDouble(r -> r.getSgv() / MGDL_PER_MMOL)
                .min();
    }

    /**
     * Epoch milliseconds of the newest stored reading that has a value, whatever its age; empty when
     * the user has none. Unlike {@link #freshReading} this does not consult LibreLinkUp upstream.
     */
    public Optional<Long> newestReadingAt(UUID userId) {
        return readingRepository.findFirstByUserIdOrderByDateTimestampDesc(userId)
                .filter(r -> r.getDateTimestamp() != null && r.getSgv() != null)
                .map(CgmReading::getDateTimestamp);
    }

    /** True when {@code readingAt} is missing or more than {@link #MAX_AGE} before {@code now}. */
    public static boolean isStale(Optional<Long> readingAt, Instant now) {
        return readingAt.map(ms -> Duration.between(Instant.ofEpochMilli(ms), now).compareTo(MAX_AGE) > 0)
                .orElse(true);
    }

    /** The newest stored reading when it has a value and a timestamp and is fresh; the raw row. */
    private Optional<CgmReading> freshNewest(UUID userId, Instant now) {
        Optional<CgmReading> newest = readingRepository.findFirstByUserIdOrderByDateTimestampDesc(userId);
        if (newest.isEmpty() || newest.get().getDateTimestamp() == null || newest.get().getSgv() == null) {
            return Optional.empty();
        }
        Duration age = Duration.between(Instant.ofEpochMilli(newest.get().getDateTimestamp()), now);
        if (age.compareTo(MAX_AGE) > 0) {
            return Optional.empty();
        }
        if (!libreLinkUpSyncService.upstreamStatus(userId).available()) {
            return Optional.empty();
        }
        return newest;
    }
}
