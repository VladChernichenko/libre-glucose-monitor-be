package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.hovorka.learning.food.CleanMealFilter.Context;
import che.glucosemonitorbe.hovorka.learning.food.CleanMealFilter.Meal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;

import static org.assertj.core.api.Assertions.assertThat;

class CleanMealFilterTest {

    private static final long MIN = 60_000L;
    private static final long T = 1_700_000_000_000L;
    private static final long NOW = T + 10 * 24 * 60 * MIN;

    private static long[] cgm(long from, long to, long stepMin) {
        List<Long> l = new ArrayList<>();
        for (long t = from; t <= to; t += stepMin * MIN) {
            l.add(t);
        }
        return l.stream().mapToLong(Long::longValue).toArray();
    }

    private static Meal meal(double carbs, double mainShare, boolean rescue) {
        return new Meal(T, carbs, List.of(new FoodShare("7", carbs * mainShare), new FoodShare(null, carbs * (1 - mainShare))), rescue);
    }

    private static Meal good() {
        return meal(40, 0.75, false);
    }

    private static Context ctx(long[] carbs, long[] bolus, List<long[]> act, LongPredicate sick, long[] cgm, long now) {
        return new Context(carbs, bolus, act, sick, cgm, now);
    }

    private static Context good(long[] carbs, long[] bolus, List<long[]> act, LongPredicate sick, long[] cgm) {
        return ctx(carbs, bolus, act, sick, cgm, NOW);
    }

    private static final long[] OWN = {T};
    private static final long[] BOLUS = {T - 10 * MIN};
    private static final long[] CGM = cgm(T - 30 * MIN, T + 200 * MIN, 5);

    private static Context base() {
        return good(OWN, BOLUS, List.of(), e -> false, CGM);
    }

    @Test
    void cleanMealTeachesItsMainFood() {
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), base())).containsEntry("7", List.of(T));
    }

    @Test
    void under15gDoesNotTeach() {
        assertThat(CleanMealFilter.teachingMeals(List.of(meal(14, 0.75, false)), base())).isEmpty();
    }

    @Test
    void mainFoodUnder60PercentDoesNotTeach() {
        assertThat(CleanMealFilter.teachingMeals(List.of(meal(40, 0.55, false)), base())).isEmpty();
    }

    @Test
    void rescueDoesNotTeach() {
        assertThat(CleanMealFilter.teachingMeals(List.of(meal(40, 0.75, true)), base())).isEmpty();
    }

    @Test
    void otherCarbsWithin60BeforeOr180AfterExclude() {
        for (long off : new long[]{-59, 179}) {
            Context c = good(new long[]{Math.min(T, T + off * MIN), Math.max(T, T + off * MIN)}, BOLUS, List.of(), e -> false, CGM);
            assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).as("offset " + off).isEmpty();
        }
        Context late = good(new long[]{T, T + 181 * MIN}, BOLUS, List.of(), e -> false, CGM);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), late)).containsKey("7");
    }

    @Test
    void noBolusFrom60BeforeTo30AfterExcludes() {
        Context c = good(OWN, new long[]{T + 31 * MIN}, List.of(), e -> false, CGM);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).isEmpty();
    }

    @Test
    void activityOverlapExcludes() {
        Context over = good(OWN, BOLUS, List.<long[]>of(new long[]{T - 90 * MIN, T - 55 * MIN}), e -> false, CGM);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), over)).isEmpty();
        Context before = good(OWN, BOLUS, List.<long[]>of(new long[]{T - 120 * MIN, T - 61 * MIN}), e -> false, CGM);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), before)).containsKey("7");
    }

    @Test
    void sickTimeExcludes() {
        Context c = good(OWN, BOLUS, List.of(), e -> e == T + 120 * MIN, CGM);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).isEmpty();
    }

    @Test
    void lowCoverageExcludes() {
        Context c = good(OWN, BOLUS, List.of(), e -> false, cgm(T, T + 60 * MIN, 5));
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).isEmpty();
        assertThat(CleanMealFilter.cgmCoverage(T, cgm(T, T + 60 * MIN, 5))).isLessThan(0.8);
    }

    @Test
    void fifteenMinuteCgmPassesCoverage() {
        long[] c15 = cgm(T, T + 195 * MIN, 15);
        assertThat(CleanMealFilter.cgmCoverage(T, c15)).isEqualTo(1.0);
        Context c = good(OWN, BOLUS, List.of(), e -> false, c15);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).containsKey("7");
    }

    @Test
    void olderThan180DaysExcluded() {
        Context c = ctx(OWN, BOLUS, List.of(), e -> false, CGM, T + 181L * 24 * 60 * MIN);
        assertThat(CleanMealFilter.teachingMeals(List.of(good()), c)).isEmpty();
    }

    @Test
    void resultsAscendingPerFood() {
        long t2 = T + 400 * MIN;
        Meal m2 = new Meal(t2, 40, List.of(new FoodShare("7", 40)), false);
        long[] cg = cgm(T - 30 * MIN, t2 + 200 * MIN, 5);
        Context c = good(new long[]{T, t2}, new long[]{T - 10 * MIN, t2 - 10 * MIN}, List.of(), e -> false, cg);
        assertThat(CleanMealFilter.teachingMeals(List.of(m2, good()), c)).containsEntry("7", List.of(T, t2));
    }
}
