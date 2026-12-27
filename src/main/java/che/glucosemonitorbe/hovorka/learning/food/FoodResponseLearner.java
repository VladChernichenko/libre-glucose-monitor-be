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
 * (neutral) one on meals it was not fitted on. Strength needs {@code MIN_STRENGTH_MEALS} and is shrunk
 * harder than speed; when the pair is refused, speed alone is tried. Pure computation; the caller supplies the replay.
 *
 * <p>Bounded (R24): at most {@link #MAX_MEALS_PER_FOOD} meals per food, the most recent, and each
 * leave-one-out refit starts from the full fit instead of neutral, which cuts the ~n² replays per food.</p>
 */
public final class FoodResponseLearner {

    public static final int MIN_CLEAN_MEALS = 3;
    /**
     * Below this many clean meals only speed is learned: strength depends on the portion size, which is
     * read from a photo and is the noisiest input, while the timing of the rise hardly depends on it.
     */
    public static final int MIN_STRENGTH_MEALS = 5;
    /** The strength coordinate is stretched by this, so its ridge sd is 0.3 / 2 = 0.15 on ln strength. */
    private static final double STRENGTH_STRETCH = 2.0;
    public static final double MIN_GAIN = 0.10;
    public static final int SAMPLES_PER_MEAL = 36;
    /** A food is fitted on at most this many clean meals, its most recent ones (R24). */
    public static final int MAX_MEALS_PER_FOOD = 20;

    /** Ridge sd 0.3 on ln factor, Huber 1.345 and 4 IRLS passes, as the twin. */
    private static final RobustFit.Config FIT_CONFIG = new RobustFit.Config(0.3, SAMPLES_PER_MEAL, 1.345, 4);
    /** Fitted vector q = [1 + ln speed, 1 + 2 ln strength]: RobustFit's ridge toward 1.0 is a ridge on ln toward 0. */
    private static final double[] LOWER = {q(FoodFactor.MIN_SPEED), qStrength(FoodFactor.MIN_STRENGTH)};
    private static final double[] UPPER = {q(FoodFactor.MAX_SPEED), qStrength(FoodFactor.MAX_STRENGTH)};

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
     * @param cleanMeals  the clean meals actually used (at most {@link #MAX_MEALS_PER_FOOD})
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

    /**
     * One food's work before normalization: its full fit, the leave-one-meal-out refit per meal (index-aligned
     * with the meals) and each meal's catalog-side (neutral) replay. All finite.
     */
    private record Fitted(FoodFactor raw, List<FoodFactor> leaveOneOut, List<List<AnchorSample>> catalog,
                          boolean speedOnly) {}

    /**
     * One entry per food with at least one clean meal, sorted by food key; unmodifiable. Each food fails
     * alone: a food whose fit or replay throws, or gives a non-finite factor or error, is NOT_BETTER at
     * {@link FoodFactor#NEUTRAL} and stays out of the normalization, so it never moves another food's factor.
     */
    public Map<String, FoodFit> learn(Input in) {
        SortedMap<String, List<Long>> meals = mealsByFood(in.cleanMeals());
        Map<String, FoodFit> out = new TreeMap<>();
        Map<String, Fitted> fitted = new TreeMap<>();
        meals.forEach((food, list) -> {
            if (list.size() < MIN_CLEAN_MEALS) {
                out.put(food, new FoodFit(food, FoodFactor.NEUTRAL, list.size(), Double.NaN, Double.NaN,
                        FoodStatus.LEARNING, List.of()));
                return;
            }
            try {
                Fitted f = fit(food, list, in.fixedFactors(), list.size() < MIN_STRENGTH_MEALS);
                if (f != null) fitted.put(food, f);
                else out.put(food, failed(food, list.size()));
            } catch (RuntimeException e) {   // e.g. an LM ConvergenceException on one food's replay
                out.put(food, failed(food, list.size()));
            }
        });
        Map<String, FoodFactor> raw = new TreeMap<>();
        fitted.forEach((food, f) -> raw.put(food, f.raw()));
        Normalization norm = FoodFactorNormalizer.of(raw, in.carbs90ByFood(), in.totalCarbs90());

        fitted.forEach((food, f) -> {
            try {
                out.put(food, pairOrSpeed(food, meals.get(food), f, norm, raw, in));
            } catch (RuntimeException e) {
                out.put(food, failed(food, meals.get(food).size()));
            }
        });
        return Collections.unmodifiableMap(out);
    }

    /** Robust fit of one food's factor over the given meals (ascending), other foods at {@code fixed}. */
    FoodFactor fitRaw(String food, List<Long> meals, Map<String, FoodFactor> fixed) {
        return fitRaw(food, meals, fixed, FoodFactor.NEUTRAL);   // q = {1, 1}
    }

    /** As {@link #fitRaw(String, List, Map)}, started from {@code start} instead of neutral. */
    FoodFactor fitRaw(String food, List<Long> meals, Map<String, FoodFactor> fixed, FoodFactor start) {
        double[] q0 = {q(start.speed()), qStrength(start.strength())};
        double[] q = robustFit.fit(p -> replayAll(food, meals, fixed, factorOf(p)), q0, LOWER, UPPER, null);
        return factorOf(q);
    }

    /** Speed alone, strength held at the catalog's 1.0. */
    private FoodFactor fitSpeed(String food, List<Long> meals, Map<String, FoodFactor> fixed, FoodFactor start) {
        double[] q = robustFit.fit(p -> replayAll(food, meals, fixed, speedOf(p)), new double[]{q(start.speed())},
                new double[]{LOWER[0]}, new double[]{UPPER[0]}, null);
        return speedOf(q);
    }

    private static FoodFactor speedOf(double[] q) {
        return new FoodFactor(Math.exp(q[0] - 1.0), 1.0).clamped();
    }

    /**
     * Full fit, then per meal the refit on the other meals (warm-started from the full fit, R24) and the
     * held-out meal's catalog replay. Null when any factor or catalog error is non-finite (the food then
     * fails alone).
     */
    private Fitted fit(String food, List<Long> meals, Map<String, FoodFactor> fixed, boolean speedOnly) {
        FoodFactor raw = speedOnly ? fitSpeed(food, meals, fixed, FoodFactor.NEUTRAL) : fitRaw(food, meals, fixed);
        if (!finite(raw)) return null;
        Map<String, FoodFactor> catalogFactors = with(fixed, food, FoodFactor.NEUTRAL);
        List<FoodFactor> loo = new ArrayList<>(meals.size());
        List<List<AnchorSample>> catalog = new ArrayList<>(meals.size());
        for (Long meal : meals) {
            List<Long> others = meals.stream().filter(m -> !m.equals(meal)).toList();
            FoodFactor refit = speedOnly ? fitSpeed(food, others, fixed, raw) : fitRaw(food, others, fixed, raw);
            List<AnchorSample> held = List.copyOf(samples(meal, catalogFactors));
            if (!finite(refit) || !finiteErrors(held)) return null;
            loo.add(refit);
            catalog.add(held);
        }
        return new Fitted(raw, List.copyOf(loo), List.copyOf(catalog), speedOnly);
    }

    /**
     * Speed and strength together when the pair passes the gate; otherwise speed alone when that passes, so a
     * strength spoiled by misread portions does not throw the food's timing away with it.
     */
    private FoodFit pairOrSpeed(String food, List<Long> meals, Fitted f, Normalization norm,
                                Map<String, FoodFactor> raw, Input in) {
        Map<String, FoodFactor> fixed = in.fixedFactors();
        FoodFit primary = gate(food, meals, f, norm, fixed);
        if (primary.status() == FoodStatus.APPLIED || f.speedOnly()) return primary;
        Fitted speed = fit(food, meals, fixed, true);
        if (speed == null) return primary;
        // The person-wide mean must see this food's speed-only fit, not the refused pair's.
        Normalization own = FoodFactorNormalizer.of(with(raw, food, speed.raw()), in.carbs90ByFood(), in.totalCarbs90());
        FoodFit alone = gate(food, meals, speed, own, fixed);
        return alone.status() == FoodStatus.APPLIED ? alone : primary;
    }

    /**
     * Leave-one-meal-out scoring and the APPLIED gate for one fitted food: each held-out meal replayed at its
     * refit factor rescaled with the full fit's normalization, against its catalog replay.
     */
    private FoodFit gate(String food, List<Long> meals, Fitted f, Normalization norm,
                         Map<String, FoodFactor> fixed) {
        List<HeldOut> heldOut = new ArrayList<>(meals.size());
        for (int i = 0; i < meals.size(); i++) {
            long meal = meals.get(i);
            List<AnchorSample> personal = List.copyOf(samples(meal, with(fixed, food, rescaled(f.leaveOneOut().get(i), norm, f))));
            if (!finiteErrors(personal)) return failed(food, meals.size());
            heldOut.add(new HeldOut(meal, f.catalog().get(i), personal));
        }
        heldOut = List.copyOf(heldOut);
        double maeCatalog = mae(heldOut, HeldOut::catalog);
        double maePersonal = mae(heldOut, HeldOut::personal);
        if (Double.isNaN(maeCatalog) || Double.isNaN(maePersonal)) {   // nothing to score: never applied
            return new FoodFit(food, FoodFactor.NEUTRAL, meals.size(), maeCatalog, maePersonal,
                    FoodStatus.NOT_BETTER, heldOut);
        }
        FoodFactor factor = rescaled(f.raw(), norm, f);
        // A catalog already at 0 error leaves nothing to beat: 0 <= 0.9 x 0 must not apply the factor.
        boolean better = maeCatalog > 0 && maePersonal <= (1.0 - MIN_GAIN) * maeCatalog;
        boolean pinned = f.raw().pinned() || factor.pinned();   // a fit that wanted past a bound is not trusted
        FoodStatus status = better && !pinned ? FoodStatus.APPLIED : FoodStatus.NOT_BETTER;
        return new FoodFit(food, factor, meals.size(), maeCatalog, maePersonal, status, heldOut);
    }

    /** A speed-only fit keeps strength at exactly 1.0: the person-wide rescaling is for strengths it fitted. */
    private static FoodFactor rescaled(FoodFactor fitted, Normalization norm, Fitted f) {
        FoodFactor scaled = norm.apply(fitted);
        return f.speedOnly() ? new FoodFactor(scaled.speed(), 1.0) : scaled;
    }

    /** A food that could not be fitted or scored: neutral, never applied, nothing held out. */
    private static FoodFit failed(String food, int cleanMeals) {
        return new FoodFit(food, FoodFactor.NEUTRAL, cleanMeals, Double.NaN, Double.NaN, FoodStatus.NOT_BETTER,
                List.of());
    }

    private static boolean finite(FoodFactor f) {
        return Double.isFinite(f.speed()) && Double.isFinite(f.strength());
    }

    private static boolean finiteErrors(List<AnchorSample> samples) {
        for (AnchorSample s : samples) {
            if (!Double.isFinite(s.error())) return false;
        }
        return true;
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

    /**
     * Distinct meal times per food, ascending, at most the {@link #MAX_MEALS_PER_FOOD} most recent; foods
     * sorted; foods without meals dropped.
     */
    private static SortedMap<String, List<Long>> mealsByFood(Map<String, List<Long>> cleanMeals) {
        SortedMap<String, List<Long>> out = new TreeMap<>();
        cleanMeals.forEach((food, list) -> {
            if (food == null || list == null) {
                return;
            }
            TreeSet<Long> distinct = new TreeSet<>();
            list.stream().filter(Objects::nonNull).forEach(distinct::add);
            while (distinct.size() > MAX_MEALS_PER_FOOD) {
                distinct.pollFirst();   // drop the oldest
            }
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
        return new FoodFactor(Math.exp(q[0] - 1.0), Math.exp((q[1] - 1.0) / STRENGTH_STRETCH)).clamped();
    }

    private static double qStrength(double factor) {
        return 1.0 + STRENGTH_STRETCH * Math.log(factor);
    }

    private static double q(double factor) {
        return 1.0 + Math.log(factor);
    }
}
