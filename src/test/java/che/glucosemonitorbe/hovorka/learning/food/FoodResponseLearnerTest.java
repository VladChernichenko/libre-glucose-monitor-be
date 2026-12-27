package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.Regime;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.HeldOut;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.Input;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class FoodResponseLearnerTest {

    private static final FoodFactor TRUTH = new FoodFactor(0.8, 1.3);
    private static final long DAY_MS = 86_400_000L;
    private static final long BASE_7 = 1_760_000_000_000L;
    private static final long BASE_8 = BASE_7 + 1_000 * DAY_MS;
    /** R2: food 7 is ~1 % of the 90-day carbs, so normalization barely moves its fit. */
    private static final Map<String, Double> CARBS_90 = Map.of("7", 60.0);
    private static final double TOTAL_CARBS_90 = 6000;

    record Call(long meal, Map<String, FoodFactor> factors) {}

    /**
     * Each meal belongs to one food. Its 36 samples (5..180 min) carry
     * error = a(h)·(strength − truth strength) + b(h)·(speed − truth speed) + noise, with the factor
     * taken from the map passed in (neutral when absent) and noise seeded by the meal alone.
     */
    private static final class SyntheticReplay implements FoodResponseLearner.MealReplay {
        private final Map<Long, String> foodOfMeal = new HashMap<>();
        private final Map<String, FoodFactor> truth = new HashMap<>();
        final List<Call> calls = new ArrayList<>();

        SyntheticReplay food(String key, FoodFactor truthFactor, List<Long> meals) {
            truth.put(key, truthFactor);
            meals.forEach(m -> foodOfMeal.put(m, key));
            return this;
        }

        @Override
        public List<AnchorSample> replay(long mealEpochMs, Map<String, FoodFactor> factors) {
            calls.add(new Call(mealEpochMs, Map.copyOf(factors)));
            return samples(mealEpochMs, factors);
        }

        List<AnchorSample> samples(long meal, Map<String, FoodFactor> factors) {
            String food = foodOfMeal.get(meal);
            FoodFactor f = factors.getOrDefault(food, FoodFactor.NEUTRAL);
            FoodFactor t = truth.get(food);
            Random noise = new Random(meal);
            List<AnchorSample> out = new ArrayList<>(FoodResponseLearner.SAMPLES_PER_MEAL);
            for (int h = 5; h <= 180; h += 5) {
                double strengthGain = 4.0 * h / 180.0;                   // more glucose delivered over time
                double speedGain = -3.0 * Math.sin(Math.PI * h / 180.0);  // slower food: lower mid-curve
                double error = strengthGain * (f.strength() - t.strength())
                        + speedGain * (f.speed() - t.speed()) + 0.1 * noise.nextGaussian();
                double actual = 8.0 + h / 60.0;
                out.add(new AnchorSample(h, actual + error, actual, 8.0, Regime.MEAL, 12));
            }
            return out;
        }
    }

    private static List<Long> meals(int n, long base) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(base + i * DAY_MS);
        return out;
    }

    private static Input input(Map<String, List<Long>> meals, Map<String, Double> carbs90, double total) {
        return new Input(meals, Map.of(), carbs90, total);
    }

    @Test
    void recoversAFoodsFactorsAndAppliesIt() {   // 6 clean meals of "7", other carbs negligible
        var replay = new SyntheticReplay().food("7", TRUTH, meals(6, BASE_7));
        var fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", meals(6, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.APPLIED);
        assertThat(fit.factor().strength()).isCloseTo(1.3, within(0.08));
        assertThat(fit.factor().speed()).isCloseTo(0.8, within(0.08));
        assertThat(fit.maePersonal()).isLessThanOrEqualTo(0.9 * fit.maeCatalog());
        assertThat(fit.cleanMeals()).isEqualTo(6);
        assertThat(fit.heldOut()).extracting(HeldOut::mealEpochMs).containsExactlyElementsOf(meals(6, BASE_7));
    }

    @Test
    void strengthNeedsFiveMealsButSpeedNeedsThree() {
        var replay = new SyntheticReplay().food("7", TRUTH, meals(4, BASE_7));
        var fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", meals(4, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.APPLIED);
        assertThat(fit.factor().strength()).isEqualTo(1.0);
        assertThat(fit.factor().speed()).isLessThan(0.9);
    }

    @Test
    void strengthIsPulledTowardTheCatalogTwiceAsHardAsSpeed() {
        // Each parameter acts on its own half of the curve with the same gain, so only the prior differs.
        FoodResponseLearner.MealReplay symmetric = (meal, factors) -> {
            FoodFactor f = factors.getOrDefault("7", FoodFactor.NEUTRAL);
            Random noise = new Random(meal);
            List<AnchorSample> out = new ArrayList<>();
            for (int h = 5; h <= 180; h += 5) {
                double miss = h <= 90 ? f.speed() - 1.3 : f.strength() - 1.3;
                double error = 0.5 * miss + 0.8 * noise.nextGaussian();
                out.add(new AnchorSample(h, 8.0 + error, 8.0, 8.0, Regime.MEAL, 12));
            }
            return out;
        };
        FoodFactor raw = new FoodResponseLearner(symmetric).fitRaw("7", meals(6, BASE_7), Map.of());
        assertThat(Math.log(raw.strength())).isLessThan(0.75 * Math.log(raw.speed()));
    }

    @Test
    void speedIsStillAppliedWhenThePairIsNotTrusted() {
        // Only the last half hour follows strength and its truth (2.0) lies past the bound, so the pair is
        // pinned and refused. The speed seen in the first 90 minutes must not be thrown away with it.
        FoodResponseLearner.MealReplay replay = (meal, factors) -> {
            FoodFactor f = factors.getOrDefault("7", FoodFactor.NEUTRAL);
            List<AnchorSample> out = new ArrayList<>();
            for (int h = 5; h <= 180; h += 5) {
                double error = h <= 90 ? 8.0 * (f.speed() - 0.9) : h > 150 ? 4.0 * (f.strength() - 2.0) : 0.0;
                out.add(new AnchorSample(h, 8.0 + error, 8.0, 8.0, Regime.MEAL, 12));
            }
            return out;
        };
        var learner = new FoodResponseLearner(replay);
        assertThat(learner.fitRaw("7", meals(6, BASE_7), Map.of()).pinned()).isTrue();
        var fit = learner.learn(input(Map.of("7", meals(6, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.APPLIED);
        assertThat(fit.factor().strength()).isEqualTo(1.0);
        assertThat(fit.factor().speed()).isBetween(0.88, 0.95);
    }

    @Test
    void twoMealsStayLearning() {
        var replay = new SyntheticReplay().food("7", TRUTH, meals(2, BASE_7));
        var fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", meals(2, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.LEARNING);
        assertThat(fit.factor()).isEqualTo(FoodFactor.NEUTRAL);
        assertThat(fit.cleanMeals()).isEqualTo(2);
        assertThat(fit.maeCatalog()).isNaN();
        assertThat(fit.maePersonal()).isNaN();
        assertThat(fit.heldOut()).isEmpty();
        assertThat(replay.calls).isEmpty();
    }

    @Test
    void noRealDifferenceIsNotBetter() {   // truth = neutral -> NOT_BETTER
        var replay = new SyntheticReplay().food("7", FoodFactor.NEUTRAL, meals(6, BASE_7));
        var fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", meals(6, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.NOT_BETTER);
        assertThat(fit.maePersonal()).isGreaterThan(0.9 * fit.maeCatalog());
    }

    @Test
    void pinnedFactorIsNotApplied() {   // truth speed 4.0; no 90-day carbs, so the stored factor sits on the bound
        var replay = new SyntheticReplay().food("7", new FoodFactor(4.0, 1.0), meals(12, BASE_7));
        var fit = new FoodResponseLearner(replay).learn(input(Map.of("7", meals(12, BASE_7)), Map.of(), 0)).get("7");
        assertThat(fit.factor().speed()).isCloseTo(FoodFactor.MAX_SPEED, within(1e-3));
        assertThat(fit.maePersonal()).isLessThanOrEqualTo(0.9 * fit.maeCatalog());   // only the pin blocks it
        assertThat(fit.status()).isEqualTo(FoodStatus.NOT_BETTER);
    }

    @Test
    void rawFitOnABoundIsNotAppliedEvenWhenTheRescaledFactorIsInside() {   // R3
        var replay = new SyntheticReplay().food("7", new FoodFactor(4.0, 1.0), meals(12, BASE_7));
        var fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", meals(12, BASE_7)), Map.of("7", 660.0), TOTAL_CARBS_90)).get("7");
        assertThat(fit.factor().pinned()).isFalse();   // 2.0 / 2^0.11 ≈ 1.85
        assertThat(fit.factor().speed()).isLessThan(FoodFactor.MAX_SPEED - 0.05);
        assertThat(fit.maePersonal()).isLessThanOrEqualTo(0.9 * fit.maeCatalog());
        assertThat(fit.status()).isEqualTo(FoodStatus.NOT_BETTER);
    }

    @Test
    void leaveOneOutUsesFullFitNormalization() {   // heldOut().size() == cleanMeals; each personal replay got the divided factor
        List<Long> meals7 = meals(5, BASE_7);
        List<Long> meals8 = meals(5, BASE_8);
        var replay = new SyntheticReplay().food("7", TRUTH, meals7).food("8", new FoodFactor(1.5, 1.5), meals8);
        Map<String, FoodFactor> fixed = Map.of("9", new FoodFactor(1.2, 1.1));
        Map<String, Double> carbs90 = Map.of("7", 30.0, "8", 60.0);
        var learner = new FoodResponseLearner(replay);

        FoodFit fit = learner.learn(new Input(Map.of("7", meals7, "8", meals8), fixed, carbs90, 100)).get("7");

        FoodFactor full7 = learner.fitRaw("7", meals7, fixed);
        var norm = FoodFactorNormalizer.of(Map.of("7", full7, "8", learner.fitRaw("8", meals8, fixed)), carbs90, 100);
        assertThat(norm.strengthDivisor()).isGreaterThan(1.2);
        assertThat(norm.speedDivisor()).isGreaterThan(1.1);
        assertThat(fit.heldOut()).hasSize(fit.cleanMeals()).hasSize(5);
        for (HeldOut h : fit.heldOut()) {
            List<Long> others = meals7.stream().filter(m -> m != h.mealEpochMs()).toList();
            FoodFactor rawLoo = learner.fitRaw("7", others, fixed, full7);   // R24: warm-started from the full fit
            FoodFactor expected = norm.apply(rawLoo);
            assertThat(Math.abs(expected.strength() - rawLoo.strength())).isGreaterThan(0.05);
            assertThat(replay.calls).anySatisfy(c -> {
                assertThat(c.meal()).isEqualTo(h.mealEpochMs());
                assertThat(c.factors().get("9")).isEqualTo(fixed.get("9"));
                assertThat(c.factors().get("7").strength()).isCloseTo(expected.strength(), within(1e-12));
                assertThat(c.factors().get("7").speed()).isCloseTo(expected.speed(), within(1e-12));
            });
            assertSameErrors(h.personal(), replay.samples(h.mealEpochMs(), Map.of("7", expected, "9", fixed.get("9"))));
            assertSameErrors(h.catalog(),
                    replay.samples(h.mealEpochMs(), Map.of("7", FoodFactor.NEUTRAL, "9", fixed.get("9"))));
        }
    }

    @Test
    void aReplayWithoutSamplesIsNotBetterWithoutMaes() {
        FoodResponseLearner.MealReplay empty = (meal, factors) -> List.of();
        var fit = new FoodResponseLearner(empty)
                .learn(input(Map.of("7", meals(3, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.status()).isEqualTo(FoodStatus.NOT_BETTER);
        assertThat(fit.factor()).isEqualTo(FoodFactor.NEUTRAL);
        assertThat(fit.maeCatalog()).isNaN();
        assertThat(fit.maePersonal()).isNaN();
        assertThat(fit.heldOut()).hasSize(3);
    }

    @Test
    void bothMaesZeroIsNotApplied() {   // C11: a perfect catalog leaves nothing to beat
        FoodResponseLearner.MealReplay perfect = (meal, factors) -> perfectSamples();
        var fit = new FoodResponseLearner(perfect)
                .learn(input(Map.of("7", meals(3, BASE_7)), CARBS_90, TOTAL_CARBS_90)).get("7");
        assertThat(fit.maeCatalog()).isZero();
        assertThat(fit.maePersonal()).isZero();
        assertThat(fit.status()).isEqualTo(FoodStatus.NOT_BETTER);
    }

    /** 36 samples, 5..180 min, each predicted exactly. */
    private static List<AnchorSample> perfectSamples() {
        List<AnchorSample> out = new ArrayList<>();
        for (int h = 5; h <= 180; h += 5) out.add(new AnchorSample(h, 7.0, 7.0, 7.0, Regime.MEAL, 12));
        return out;
    }

    @Test
    void warmStartedLeaveOneOutRefitsRecoverTheColdStartFactors() {   // R24: same optimum within tolerance
        List<Long> meals7 = meals(6, BASE_7);
        var learner = new FoodResponseLearner(new SyntheticReplay().food("7", TRUTH, meals7));
        FoodFactor full = learner.fitRaw("7", meals7, Map.of());
        for (Long held : meals7) {
            List<Long> others = meals7.stream().filter(m -> !m.equals(held)).toList();
            FoodFactor warm = learner.fitRaw("7", others, Map.of(), full);
            FoodFactor cold = learner.fitRaw("7", others, Map.of());
            assertThat(warm.speed()).isCloseTo(cold.speed(), within(0.01));
            assertThat(warm.strength()).isCloseTo(cold.strength(), within(0.01));
        }
    }

    @Test
    void usesAtMostTheTwentyMostRecentCleanMealsOfAFood() {   // R24
        List<Long> all = meals(25, BASE_7);
        List<Long> newestFirst = new ArrayList<>(all);
        java.util.Collections.reverse(newestFirst);
        var replay = new SyntheticReplay().food("7", TRUTH, all);

        FoodFit fit = new FoodResponseLearner(replay)
                .learn(input(Map.of("7", newestFirst), CARBS_90, TOTAL_CARBS_90)).get("7");

        List<Long> recent = all.subList(5, 25);
        assertThat(fit.cleanMeals()).isEqualTo(20);
        assertThat(fit.heldOut()).extracting(HeldOut::mealEpochMs).containsExactlyElementsOf(recent);
        assertThat(replay.calls).extracting(Call::meal).doesNotContainAnyElementsOf(all.subList(0, 5));
        assertThat(fit.status()).isEqualTo(FoodStatus.APPLIED);
    }

    @Test
    void foodsWithoutMealsAreAbsentAndTheResultIsSortedAndUnmodifiable() {
        var replay = new SyntheticReplay().food("7", TRUTH, meals(1, BASE_7)).food("8", TRUTH, meals(2, BASE_8));
        Map<String, FoodFit> fits = new FoodResponseLearner(replay).learn(input(
                Map.of("9", List.of(), "8", meals(2, BASE_8), "7", meals(1, BASE_7)), CARBS_90, TOTAL_CARBS_90));
        assertThat(fits.keySet()).containsExactly("7", "8");
        assertThatThrownBy(() -> fits.put("9", null)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aFoodWhoseReplayThrowsOrGivesNaNFailsAloneAndStaysOutOfTheNormalization() {
        List<Long> meals7 = meals(6, BASE_7);
        List<Long> meals8 = meals(4, BASE_8);
        // Food 8 weighs 10 % of the 90-day carbs: had its fit entered the normalization it would move 7's factor.
        Map<String, Double> carbs90 = Map.of("7", 60.0, "8", 600.0);
        var good = new SyntheticReplay().food("7", TRUTH, meals7).food("8", new FoodFactor(1.5, 1.5), meals8);
        FoodFit without8 = new FoodResponseLearner(good)
                .learn(new Input(Map.of("7", meals7), Map.of(), carbs90, TOTAL_CARBS_90)).get("7");
        assertThat(without8.status()).isEqualTo(FoodStatus.APPLIED);

        FoodResponseLearner.MealReplay throwing = (meal, factors) -> {
            if (meals8.contains(meal)) throw new IllegalStateException("LM blew up on food 8");
            return good.replay(meal, factors);
        };
        FoodResponseLearner.MealReplay nan = (meal, factors) -> meals8.contains(meal)
                ? good.samples(meal, factors).stream().map(s -> new AnchorSample(s.horizonMin(), Double.NaN,
                        s.actual(), s.baseline(), s.regime(), s.hourOfDay())).toList()
                : good.replay(meal, factors);
        for (FoodResponseLearner.MealReplay replay : List.of(throwing, nan)) {
            Map<String, FoodFit> fits = new FoodResponseLearner(replay)
                    .learn(new Input(Map.of("7", meals7, "8", meals8), Map.of(), carbs90, TOTAL_CARBS_90));

            FoodFit fit7 = fits.get("7");
            assertThat(fit7.status()).isEqualTo(FoodStatus.APPLIED);
            assertThat(fit7.factor()).isEqualTo(without8.factor());
            assertThat(fit7.maePersonal()).isEqualTo(without8.maePersonal());
            FoodFit fit8 = fits.get("8");
            assertThat(fit8.status()).isEqualTo(FoodStatus.NOT_BETTER);
            assertThat(fit8.factor()).isEqualTo(FoodFactor.NEUTRAL);
            assertThat(fit8.cleanMeals()).isEqualTo(4);
            assertThat(fit8.maeCatalog()).isNaN();
            assertThat(fit8.maePersonal()).isNaN();
        }
    }

    private static void assertSameErrors(List<AnchorSample> actual, List<AnchorSample> expected) {
        assertThat(actual).hasSameSizeAs(expected);
        for (int i = 0; i < expected.size(); i++) {
            assertThat(actual.get(i).error()).isCloseTo(expected.get(i).error(), within(1e-9));
        }
    }
}
