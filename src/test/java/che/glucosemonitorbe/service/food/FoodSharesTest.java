package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot.FoodMassBreakdown;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class FoodSharesTest {

    private static NutritionSnapshot snapshot(FoodMassBreakdown... items) {
        return NutritionSnapshot.builder().foodMassBreakdown(List.of(items)).build();
    }

    private static FoodMassBreakdown item(Long foodId, Double carbs) {
        return FoodMassBreakdown.builder().foodId(foodId).carbs(carbs).build();
    }

    @Test
    void zeroAndNaNCarbItemsAreIgnored() {
        assertThat(FoodShares.of(snapshot(item(7L, 0.0), item(8L, Double.NaN), item(9L, -3.0),
                item(10L, Double.POSITIVE_INFINITY)))).isEmpty();
    }

    @Test
    void nullBreakdownMeansNoShares() {
        assertThat(FoodShares.of(NutritionSnapshot.builder().build())).isEmpty();
    }

    @Test
    void mainShareUsesBreakdownSumNotNoteCarbs() {
        assertThat(FoodShares.main(FoodShares.of(snapshot(item(7L, 30.0), item(null, 10.0))), 0.6))
                .contains(new FoodShare("7", 30.0));
    }

    @Test
    void unkeyedMainItemIsNoMainFood() {
        assertThat(FoodShares.main(List.of(new FoodShare(null, 30), new FoodShare("7", 10)), 0.6)).isEmpty();
    }

    @Test
    void sameFoodItemsAreSummedBeforeTheFractionRule() {
        assertThat(FoodShares.main(List.of(new FoodShare("7", 20), new FoodShare("7", 15), new FoodShare(null, 10)), 0.6))
                .isEqualTo(Optional.of(new FoodShare("7", 35.0)));
    }
}
