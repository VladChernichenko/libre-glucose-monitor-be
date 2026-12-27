package che.glucosemonitorbe.assistant.snapshot;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Rolling forecast hit rate over the last 14 days. Only the +60 and +120 checks count: +240 is
 * dominated by unlogged food/insulin and is reported per snapshot, not in the headline number.
 *
 * <p>The percent is withheld until {@link #MIN_CHECKS} checks are scored: a new user's first one or
 * two checks would otherwise read as "100%" (or "0%") and be quoted as how reliable the forecast is.
 * With 20 checks a 75% rate is still uncertain by about 18 points either way (95% Wilson interval),
 * which is as rough as a headline number should get.</p>
 */
@Service
@RequiredArgsConstructor
public class HitRateService {

    public static final Duration WINDOW = Duration.ofDays(14);

    /** Scored checks needed before the percent is shown. */
    public static final int MIN_CHECKS = 20;

    private final ForecastSnapshotRepository repository;

    /**
     * {@code percent} is null until {@code checks} reaches {@code minChecks}; the app then shows the twin
     * as still learning instead of a percentage.
     */
    public record HitRate(int hits, int checks, Double percent, int minChecks) {
        public HitRate(int hits, int checks, Double percent) {
            this(hits, checks, percent, MIN_CHECKS);
        }
    }

    /**
     * Meals forecast right over all time, for the learning gate. Not limited to {@link #WINDOW}: a forecast
     * once earned must not disappear again because the user logged less for a while.
     */
    public int goodMeals(UUID userId) {
        return repository.countGoodMeals(userId);
    }

    public HitRate hitRate(UUID userId, Instant now) {
        int hits = 0;
        int checks = 0;
        for (ForecastSnapshot s : repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(
                userId, now.minus(WINDOW))) {
            if (s.isExcluded()) continue;
            for (Boolean hit : new Boolean[] {s.getCheck60Hit(), s.getCheck120Hit()}) {
                if (hit == null) continue;
                checks++;
                if (hit) hits++;
            }
        }
        return new HitRate(hits, checks, checks < MIN_CHECKS ? null : 100.0 * hits / checks, MIN_CHECKS);
    }
}
