package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.RobustFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodFactorNormalizer.Normalization;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Learns a per-food speed and strength from a user's clean meals: each meal is replayed through the
 * forecast with a candidate factor for its food and the factor is fitted robustly to the CGM error.
 * Fitted factors are then rescaled so the person-wide mean stays neutral ({@link FoodFactorNormalizer}),
 * and each food is gated by leave-one-meal-out: APPLIED only when the personal factor beats the catalog
 * (neutral) one on meals it was not fitted on. Pure computation; the caller supplies the replay.
 */
public final class FoodResponseLearner {

    public static final int MIN_CLEAN_MEALS = 3;
    public static final double MIN_GAIN = 0.10;
    public static final int SAMPLES_PER_MEAL = 36;

    /** Ridge sd 0.3 on ln factor, Huber 1.345 and 4 IRLS passes, as the twin. */
    private static final RobustFit.Config FIT_CONFIG = new RobustFit.Config(0.3, SAMPLES_PER_MEAL, 1.345, 4);
    /** Fitted vector q = [1 + ln speed, 1 + ln strength]: RobustFit's ridge toward 1.0 is a ridge on ln toward 0. */
    private static final double[] START = {1.0, 1.0};
    private static final double[] LOWER = {q(FoodFactor.MIN_SPEED), q(FoodFactor.MIN_STRENGTH)};
    private static final double[] UPPER = {q(FoodFactor.MAX_SPEED), q(FoodFactor.MAX_STRENGTH)};

    /** Replays the forecast anchored at one meal and scores it against CGM. */
    @FunctionalInterface
    public interface MealReplay {
        /**
         * @param factors food factors to apply, by food key (a missing key means neutral)
         * @return the meal's samples; the same count and order for any factors (the fit relies on it)
         */
        List<AnchorSample> replay(long mealEpochMs, Map<String, FoodFactor> factors);
    }

    /**
     * @param cleanMeals    clean meal times (epoch ms) per food key; duplicates count once
     * @param fixedFactors  factors of the other foods, held fixed while one food is fitted
     * @param carbs90ByFood grams of carbs per food key over the last 90 days
     * @param totalCarbs90  all grams of carbs over the last 90 days
     */
    public record Input(Map<String, List<Long>> cleanMeals, Map<String, FoodFactor> fixedFactors,
                        Map<String, Double> carbs90ByFood, double totalCarbs90) {
        public Input {
            cleanMeals = cleanMeals == null ? Map.of() : cleanMeals;
            fixedFactors = fixedFactors == null ? Map.of() : fixedFactors;
            carbs90ByFood = carbs90ByFood == null ? Map.of() : carbs90ByFood;
        }
    }

    /** One held-out meal replayed with the food at catalog (neutral) and at its leave-one-out personal factor. */
    public record HeldOut(long mealEpochMs, List<AnchorSample> catalog, List<AnchorSample> personal) {}

    /**
     * @param factor rescaled and clamped full-fit factor ({@link FoodFactor#NEUTRAL} while LEARNING or when
     *               the replay gave nothing to score)
     * @param maeCatalog  leave-one-out mean |error| at the catalog factor, NaN when not scored
     * @param maePersonal leave-one-out mean |error| at the personal factor, NaN when not scored
     */
    public record FoodFit(String foodKey, FoodFactor factor, int cleanMeals, double maeCatalog,
                          double maePersonal, FoodStatus status, List<HeldOut> heldOut) {}

    private final MealReplay replay;
    private final RobustFit robustFit = new RobustFit(FIT_CONFIG);

    public FoodResponseLearner(MealReplay replay) {
        this.replay = Objects.requireNonNull(replay, "replay");
    }

    /** One entry per food with at least one clean meal, sorted by food key; unmodifiable. */
    public Map<String, FoodFit> learn(Input in) {
        SortedMap<String, List<Long>> meals = mealsByFood(in.cleanMeals());
        Map<String, FoodFactor> raw = new TreeMap<>();
        meals.forEach((food, list) -> {
            if (list.size() >= MIN_CLEAN_MEALS) {
                raw.put(food, fitRaw(food, list, in.fixedFactors()));
            }
        });
        Normalization norm = FoodFactorNormalizer.of(raw, in.carbs90ByFood(), in.totalCarbs90());

        Map<String, FoodFit> out = new TreeMap<>();
        meals.forEach((food, list) -> out.put(food, raw.containsKey(food)
                ? gate(food, list, raw.get(food), norm, in.fixedFactors())
                : new FoodFit(food, FoodFactor.NEUTRAL, list.size(), Double.NaN, Double.NaN,
                        FoodStatus.LEARNING, List.of())));
        return Collections.unmodifiableMap(out);
    }

    /** Robust fit of one food's factor over the given meals (ascending), other foods at {@code fixed}. */
    FoodFactor fitRaw(String food, List<Long> meals, Map<String, FoodFactor> fixed) {
        double[] q = robustFit.fit(p -> replayAll(food, meals, fixed, factorOf(p)), START, LOWER, UPPER, null);
        return factorOf(q);
    }

    /** Leave-one-meal-out scoring and the APPLIED gate for one fitted food. */
    private FoodFit gate(String food, List<Long> meals, FoodFactor raw, Normalization norm,
                         Map<String, FoodFactor> fixed) {
        List<HeldOut> heldOut = leaveOneOut(food, meals, norm, fixed);
        double maeCatalog = mae(heldOut, HeldOut::catalog);
        double maePersonal = mae(heldOut, HeldOut::personal);
        if (Double.isNaN(maeCatalog) || Double.isNaN(maePersonal)) {   // nothing to score: never applied
            return new FoodFit(food, FoodFactor.NEUTRAL, meals.size(), maeCatalog, maePersonal,
                    FoodStatus.NOT_BETTER, heldOut);
        }
        FoodFactor factor = norm.apply(raw);
        boolean better = maePersonal <= (1.0 - MIN_GAIN) * maeCatalog;
        boolean pinned = raw.pinned() || factor.pinned();   // a fit that wanted past a bound is not trusted
        FoodStatus status = better && !pinned ? FoodStatus.APPLIED : FoodStatus.NOT_BETTER;
        return new FoodFit(food, factor, meals.size(), maeCatalog, maePersonal, status, heldOut);
    }

    /** Per meal: refit on the other meals, rescale with the full fit's normalization, replay the held-out meal. */
    private List<HeldOut> leaveOneOut(String food, List<Long> meals, Normalization norm,
                                      Map<String, FoodFactor> fixed) {
        List<HeldOut> out = new ArrayList<>(meals.size());
        for (Long meal : meals) {
            List<Long> others = meals.stream().filter(m -> !m.equals(meal)).toList();
            FoodFactor personal = norm.apply(fitRaw(food, others, fixed));
            out.add(new HeldOut(meal,
                    List.copyOf(samples(meal, with(fixed, food, FoodFactor.NEUTRAL))),
                    List.copyOf(samples(meal, with(fixed, food, personal)))));
        }
        return List.copyOf(out);
    }

    private List<AnchorSample> replayAll(String food, List<Long> meals, Map<String, FoodFactor> fixed,
                                         FoodFactor factor) {
        Map<String, FoodFactor> factors = with(fixed, food, factor);
        List<AnchorSample> all = new ArrayList<>(meals.size() * SAMPLES_PER_MEAL);
        for (Long meal : meals) {
            all.addAll(samples(meal, factors));
        }
        return all;
    }

    /** A meal's samples; a null replay counts as no samples. */
    private List<AnchorSample> samples(long meal, Map<String, FoodFactor> factors) {
        List<AnchorSample> s = replay.replay(meal, factors);
        return s == null ? List.of() : s;
    }

    /** Mean |error| pooled over every held-out sample on one side; NaN when there is none. */
    private static double mae(List<HeldOut> heldOut, Function<HeldOut, List<AnchorSample>> side) {
        double sum = 0;
        int n = 0;
        for (HeldOut h : heldOut) {
            for (AnchorSample s : side.apply(h)) {
                sum += s.absError();
                n++;
            }
        }
        return n == 0 ? Double.NaN : sum / n;
    }

    /** Distinct meal times per food, ascending, foods sorted; foods without meals dropped. */
    private static SortedMap<String, List<Long>> mealsByFood(Map<String, List<Long>> cleanMeals) {
        SortedMap<String, List<Long>> out = new TreeMap<>();
        cleanMeals.forEach((food, list) -> {
            if (food == null || list == null) {
                return;
            }
            TreeSet<Long> distinct = new TreeSet<>();
            list.stream().filter(Objects::nonNull).forEach(distinct::add);
            if (!distinct.isEmpty()) {
                out.put(food, List.copyOf(distinct));
            }
        });
        return out;
    }

    private static Map<String, FoodFactor> with(Map<String, FoodFactor> fixed, String food, FoodFactor factor) {
        Map<String, FoodFactor> m = new HashMap<>(fixed);
        m.put(food, factor);
        return Collections.unmodifiableMap(m);
    }

    private static FoodFactor factorOf(double[] q) {
        return new FoodFactor(Math.exp(q[0] - 1.0), Math.exp(q[1] - 1.0)).clamped();
    }

    private static double q(double factor) {
        return 1.0 + Math.log(factor);
    }
}
