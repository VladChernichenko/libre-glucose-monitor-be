package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;

import java.util.Comparator;
import java.util.List;

/**
 * What the CGM really did in the 4 h after a meal: peak over the first 2 h and the minutes spent tight,
 * in range and under. Counted on 1-minute steps over 0–240 min with linear interpolation between
 * neighbouring readings; a step counts only when its bracketing readings are at most 20 min apart.
 */
public final class MealOutcomeMetrics {

    public static final int WINDOW_MIN = 240;
    public static final int PEAK_MIN = 120;
    public static final long MAX_GAP_MS = 20 * 60_000L;
    public static final double TIGHT_LOW = 3.9;
    public static final double TIGHT_HIGH = 7.8;
    public static final double RANGE_HIGH = 10.0;

    private MealOutcomeMetrics() {}

    /** peak0to120 is NaN when no step in 0–120 min counted (never a fake 0). coverage = counted steps / 240. */
    public record Outcome(double peak0to120, int minutesTight, int minutesInRange, int minutesUnder, double coverage) {
        /** Number of counted 1-minute steps. */
        public int countedMinutes() {
            return (int) Math.round(coverage * WINDOW_MIN);
        }

        /** True when at least one step in 0–120 min counted, so {@link #peak0to120()} is a real value. */
        public boolean hasPeak() {
            return !Double.isNaN(peak0to120);
        }
    }

    public static Outcome of(long mealEpochMs, List<Reading> cgm) {
        List<Reading> sorted = cgm.stream().sorted(Comparator.comparingLong(Reading::epochMs)).toList();
        int tight = 0, inRange = 0, under = 0, counted = 0;
        double peak = Double.NEGATIVE_INFINITY;
        int next = 0;   // first reading at or after the step time
        for (int m = 0; m < WINDOW_MIN; m++) {
            long t = mealEpochMs + m * 60_000L;
            while (next < sorted.size() && sorted.get(next).epochMs() < t) next++;
            if (next >= sorted.size()) break;
            Reading after = sorted.get(next);
            Reading before = after.epochMs() == t ? after : (next > 0 ? sorted.get(next - 1) : null);
            if (before == null || after.epochMs() - before.epochMs() > MAX_GAP_MS) continue;
            double v = before.epochMs() == after.epochMs() ? after.mmol()
                    : before.mmol() + (after.mmol() - before.mmol())
                    * (double) (t - before.epochMs()) / (after.epochMs() - before.epochMs());
            counted++;
            if (m <= PEAK_MIN) peak = Math.max(peak, v);
            if (v < TIGHT_LOW) under++;
            if (v >= TIGHT_LOW && v <= TIGHT_HIGH) tight++;
            if (v >= TIGHT_LOW && v <= RANGE_HIGH) inRange++;
        }
        return new Outcome(Double.isInfinite(peak) ? Double.NaN : peak, tight, inRange, under, counted / (double) WINDOW_MIN);
    }
}
