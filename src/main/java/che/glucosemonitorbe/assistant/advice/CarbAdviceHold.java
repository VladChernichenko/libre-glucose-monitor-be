package che.glucosemonitorbe.assistant.advice;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * No-flicker hold for {@link CarbAdvice} (spec §6.13): once shown, the advice stays until two
 * consecutive NEW stored CGM readings no longer meet the trigger. Counted per stored reading time,
 * not per API call, so the dashboard polling the same reading twice never counts twice.
 *
 * <p>In memory, per user: a restart drops the hold, which at worst lets the advice go one reading
 * early or reappear on the next triggering reading.
 */
@Component
public class CarbAdviceHold {

    /** Consecutive new non-triggering readings that end the hold. */
    static final int CLEARING_READINGS = 2;

    /** {@code carbNotes}: keys of the carb notes the held advice's forecast already knew about. */
    private record Held(CarbAdvice advice, LocalDateTime readingTime, int clearStreak, Set<String> carbNotes) {}

    private final Map<UUID, Held> held = new ConcurrentHashMap<>();

    /** The trigger is met on the reading stored at {@code readingTime}: show and hold {@code advice}. */
    public CarbAdvice triggered(UUID userId, LocalDateTime readingTime, CarbAdvice advice) {
        return triggered(userId, readingTime, advice, Set.of());
    }

    /** As {@link #triggered(UUID, LocalDateTime, CarbAdvice)}, remembering the carb notes the advice saw. */
    public CarbAdvice triggered(UUID userId, LocalDateTime readingTime, CarbAdvice advice, Set<String> carbNotes) {
        held.put(userId, new Held(advice, readingTime, 0, Set.copyOf(carbNotes)));
        return advice;
    }

    /**
     * Whether advice is held and {@code currentCarbNotes} has a carb note its forecast did not know
     * about: carbs logged after the advice was computed.
     */
    public boolean carbsLoggedSince(UUID userId, Set<String> currentCarbNotes) {
        Held h = held.get(userId);
        return h != null && !h.carbNotes().containsAll(currentCarbNotes);
    }

    /**
     * The trigger is not met on the reading stored at {@code readingTime}. Returns the held advice
     * while the hold lasts, else empty.
     */
    public Optional<CarbAdvice> notTriggered(UUID userId, LocalDateTime readingTime) {
        Held after = held.computeIfPresent(userId, (id, h) -> {
            boolean newReading = readingTime != null
                    && (h.readingTime() == null || readingTime.isAfter(h.readingTime()));
            if (!newReading) return h;
            // A held card from before a data gap describes a forecast that no longer applies.
            if (h.readingTime() != null
                    && Duration.between(h.readingTime(), readingTime).compareTo(CgmFreshnessService.MAX_AGE) > 0) {
                return null;
            }
            int streak = h.clearStreak() + 1;
            return streak >= CLEARING_READINGS ? null : new Held(h.advice(), readingTime, streak, h.carbNotes());
        });
        return after == null ? Optional.empty() : Optional.of(after.advice());
    }

    /** Drop the hold, e.g. when the low flow takes over. */
    public void clear(UUID userId) {
        held.remove(userId);
    }
}
