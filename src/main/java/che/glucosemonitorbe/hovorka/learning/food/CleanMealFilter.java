package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.service.food.FoodShares;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongPredicate;

/**
 * Picks the meals that may teach a catalog food its personal factors: meals whose response is not
 * confounded by other carbs, missing boluses, exercise, illness, CGM gaps or old data. Pure and stateless.
 */
public final class CleanMealFilter {

    static final long MINUTE_MS = 60_000L;
    static final double MIN_CARBS = 15.0;
    static final double MIN_MAIN_FRACTION = 0.60;
    static final long CARB_WINDOW_BEFORE_MIN = 60;
    static final long CARB_WINDOW_AFTER_MIN = 180;
    static final long BOLUS_WINDOW_BEFORE_MIN = 60;
    static final long BOLUS_WINDOW_AFTER_MIN = 30;
    static final long ACTIVITY_WINDOW_BEFORE_MIN = 60;
    static final long ACTIVITY_WINDOW_AFTER_MIN = 180;
    static final long SICK_CHECK_STEP_MIN = 15;
    static final long SICK_CHECK_END_MIN = 180;
    static final long COVERAGE_SLOT_MIN = 5;
    static final long COVERAGE_END_MIN = 180;
    static final int COVERAGE_SLOTS = (int) (COVERAGE_END_MIN / COVERAGE_SLOT_MIN);
    static final long COVERAGE_TOLERANCE_MS = 450_000L; // 7.5 min
    static final double MIN_COVERAGE = 0.80;
    static final long MAX_AGE_MS = 180L * 24 * 60 * MINUTE_MS;

    private CleanMealFilter() {
    }

    public record Meal(long epochMs, double carbs, List<FoodShare> shares, boolean rescue) {
    }

    /** Arrays are sorted ascending; {@code activitySpans} items are {startMs, endMs}. */
    public record Context(long[] carbEntryEpochs, long[] rapidBolusEpochs, List<long[]> activitySpans,
                          LongPredicate sick, long[] cgmEpochs, long nowMs) {
    }

    /** Main food key to the ascending epochs of the meals that may teach it; foods with none are absent. */
    public static Map<String, List<Long>> teachingMeals(List<Meal> meals, Context ctx) {
        Map<String, List<Long>> out = new TreeMap<>();
        for (Meal m : meals) {
            var main = FoodShares.main(m.shares(), MIN_MAIN_FRACTION);
            if (main.isPresent() && isClean(m, ctx)) {
                out.computeIfAbsent(main.get().foodKey(), k -> new ArrayList<>()).add(m.epochMs());
            }
        }
        Map<String, List<Long>> result = new TreeMap<>();
        out.forEach((k, v) -> {
            List<Long> sorted = new ArrayList<>(v);
            Collections.sort(sorted);
            result.put(k, Collections.unmodifiableList(sorted));
        });
        return Collections.unmodifiableMap(result);
    }

    /** Share of the 36 five-minute slots in (0, 180] min after the meal with a reading within 7.5 min. */
    public static double cgmCoverage(long mealMs, long[] cgmEpochs) {
        int covered = 0;
        for (int i = 1; i <= COVERAGE_SLOTS; i++) {
            long slot = mealMs + i * COVERAGE_SLOT_MIN * MINUTE_MS;
            int idx = lowerBound(cgmEpochs, slot - COVERAGE_TOLERANCE_MS);
            if (idx < cgmEpochs.length && cgmEpochs[idx] <= slot + COVERAGE_TOLERANCE_MS) {
                covered++;
            }
        }
        return (double) covered / COVERAGE_SLOTS;
    }

    private static boolean isClean(Meal m, Context ctx) {
        long t = m.epochMs();
        if (m.rescue() || !(m.carbs() >= MIN_CARBS) || ctx.nowMs() - t > MAX_AGE_MS) {
            return false;
        }
        // The meal's own carb entry sits at T: one occurrence is allowed, any further one is "other carbs".
        if (countIn(ctx.carbEntryEpochs(), t - CARB_WINDOW_BEFORE_MIN * MINUTE_MS,
                t + CARB_WINDOW_AFTER_MIN * MINUTE_MS) > (contains(ctx.carbEntryEpochs(), t) ? 1 : 0)) {
            return false;
        }
        if (countIn(ctx.rapidBolusEpochs(), t - BOLUS_WINDOW_BEFORE_MIN * MINUTE_MS,
                t + BOLUS_WINDOW_AFTER_MIN * MINUTE_MS) == 0) {
            return false;
        }
        long from = t - ACTIVITY_WINDOW_BEFORE_MIN * MINUTE_MS;
        long to = t + ACTIVITY_WINDOW_AFTER_MIN * MINUTE_MS;
        for (long[] span : ctx.activitySpans()) {
            if (span[0] <= to && span[1] >= from) {
                return false;
            }
        }
        for (long min = 0; min <= SICK_CHECK_END_MIN; min += SICK_CHECK_STEP_MIN) {
            if (ctx.sick().test(t + min * MINUTE_MS)) {
                return false;
            }
        }
        return cgmCoverage(t, ctx.cgmEpochs()) >= MIN_COVERAGE;
    }

    private static boolean contains(long[] sorted, long v) {
        return Arrays.binarySearch(sorted, v) >= 0;
    }

    /** Count of values in [from, to] in a sorted array. */
    private static int countIn(long[] sorted, long from, long to) {
        int lo = lowerBound(sorted, from);
        int hi = lowerBound(sorted, to + 1);
        return hi - lo;
    }

    /** Index of the first element >= key. */
    private static int lowerBound(long[] sorted, long key) {
        int lo = 0;
        int hi = sorted.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sorted[mid] < key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
