package che.glucosemonitorbe.hovorka.learning.food;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class FoodFactorBlendTest {

    @Test
    void blendsSpeedGeometricallyAndStrengthArithmetically() {
        var f = FoodFactorBlend.blend(List.of(new FoodShare("1", 30), new FoodShare("2", 10)),
                k -> k.equals("1") ? new FoodFactor(2.0, 1.4) : null);
        assertThat(f.speed()).isCloseTo(Math.pow(2.0, 0.75), within(1e-12));
        assertThat(f.strength()).isCloseTo(0.75 * 1.4 + 0.25, within(1e-12));
    }

    @Test
    void noAppliedShareIsExactlyNeutral() {
        assertThat(FoodFactorBlend.blend(List.of(new FoodShare(null, 40)), k -> null)).isSameAs(FoodFactor.NEUTRAL);
    }

    @Test
    void emptySharesAreNeutral() {
        assertThat(FoodFactorBlend.blend(List.of(), k -> new FoodFactor(2, 1.6))).isSameAs(FoodFactor.NEUTRAL);
    }

    @Test
    void nullKeyCountsAsNeutralInTheWeights() {
        var f = FoodFactorBlend.blend(List.of(new FoodShare("1", 10), new FoodShare(null, 10)),
                k -> new FoodFactor(2.0, 1.5));
        assertThat(f.speed()).isCloseTo(Math.pow(2.0, 0.5), within(1e-12));
        assertThat(f.strength()).isCloseTo(1.25, within(1e-12));
    }

    @Test
    void pinnedWhenWithinToleranceOfAnyBound() {
        assertThat(new FoodFactor(2.0, 1.0).pinned()).isTrue();
        assertThat(new FoodFactor(1.0, 0.6005).pinned()).isTrue();
        assertThat(new FoodFactor(0.5, 1.6).pinned()).isTrue();
        assertThat(new FoodFactor(1.2, 1.2).pinned()).isFalse();
        assertThat(new FoodFactor(3.0, 0.1).clamped()).isEqualTo(new FoodFactor(2.0, 0.6));
    }
}
