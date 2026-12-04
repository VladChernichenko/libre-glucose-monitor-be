package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.hovorka.learning.food.FoodFactorNormalizer.Normalization;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class FoodFactorNormalizerTest {

    @Test
    void strengthMeanIsOneOverAllCarbs() {   // food 7: 60 g at 1.5, other 40 g -> divisor 1.3
        var n = FoodFactorNormalizer.of(Map.of("7", new FoodFactor(1, 1.5)), Map.of("7", 60.0), 100);
        assertThat(n.strengthDivisor()).isCloseTo(1.3, within(1e-12));
        assertThat(n.speedDivisor()).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void speedUsesGeometricMean() {   // 7: 50 g at 2.0, 8: 50 g at 0.5 -> speedDivisor 1.0
        var n = FoodFactorNormalizer.of(
                Map.of("7", new FoodFactor(2.0, 1.0), "8", new FoodFactor(0.5, 1.0)),
                Map.of("7", 50.0, "8", 50.0), 100);
        assertThat(n.speedDivisor()).isCloseTo(1.0, within(1e-12));

        var other = FoodFactorNormalizer.of(Map.of("7", new FoodFactor(2.0, 1.0)), Map.of("7", 50.0), 100);
        assertThat(other.speedDivisor()).isCloseTo(Math.sqrt(2.0), within(1e-12));   // other 50 g at 1.0
    }

    @Test
    void clampsAfterRescaling() {   // 7: 90 g at 0.6, 8: 10 g at 1.6 -> strength divisor 0.7
        var n = FoodFactorNormalizer.of(
                Map.of("7", new FoodFactor(1.0, 0.6), "8", new FoodFactor(1.0, 1.6)),
                Map.of("7", 90.0, "8", 10.0), 100);
        assertThat(n.strengthDivisor()).isCloseTo(0.7, within(1e-12));
        assertThat(n.apply(new FoodFactor(1.0, 1.6)).strength()).isEqualTo(FoodFactor.MAX_STRENGTH);   // 2.29 -> 1.6
        assertThat(n.apply(new FoodFactor(1.0, 0.6)).strength()).isCloseTo(0.6 / 0.7, within(1e-12));

        assertThat(new Normalization(0.5, 0.2).apply(new FoodFactor(0.5, 1.0)))
                .isEqualTo(new FoodFactor(FoodFactor.MAX_SPEED, FoodFactor.MAX_STRENGTH));
    }

    @Test
    void noNinetyDayCarbsMeansNoRescaling() {
        var fitted = Map.of("7", new FoodFactor(2.0, 1.5));
        assertThat(FoodFactorNormalizer.of(fitted, Map.of("7", 60.0), 0)).isEqualTo(new Normalization(1, 1));
        assertThat(FoodFactorNormalizer.of(fitted, Map.of("7", 60.0), -5)).isEqualTo(new Normalization(1, 1));
    }

    @Test
    void aFittedFoodWithoutNinetyDayCarbsWeighsNothing() {
        var n = FoodFactorNormalizer.of(Map.of("7", new FoodFactor(2.0, 1.5)), Map.of("8", 60.0), 100);
        assertThat(n.strengthDivisor()).isCloseTo(1.0, within(1e-12));
        assertThat(n.speedDivisor()).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void nonFiniteGramsWeighNothing() {   // C11: +infinity or NaN grams count as 0, never poison the means
        var fitted = Map.of("7", new FoodFactor(2.0, 1.5), "8", new FoodFactor(0.5, 0.8));
        var n = FoodFactorNormalizer.of(fitted, Map.of("7", Double.POSITIVE_INFINITY, "8", Double.NaN), 100);
        assertThat(n.strengthDivisor()).isCloseTo(1.0, within(1e-12));
        assertThat(n.speedDivisor()).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void fittedCarbsAboveTheTotalCountAsAllTheCarbs() {   // inconsistent inputs: 150 g of 7 in a 100 g total
        var n = FoodFactorNormalizer.of(Map.of("7", new FoodFactor(2.0, 1.5)), Map.of("7", 150.0), 100);
        assertThat(n.strengthDivisor()).isCloseTo(1.5, within(1e-12));
        assertThat(n.speedDivisor()).isCloseTo(2.0, within(1e-12));
    }
}
