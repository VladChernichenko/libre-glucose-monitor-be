package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BorrowedGiResolverTest {

    private static Match m(long id, String name, String category) {
        return new Match(id, name, category, 10, 1, 1, 1, 50, 40.0, "measured", "src", null, null, 100);
    }

    @Test
    void preparedVariantBorrowsFromPlainFood() {
        Match carrot = m(1, "carrot", "vegetable");
        Optional<Match> donor = BorrowedGiResolver.findDonor("carrot boiled", "vegetable",
                List.of(carrot, m(2, "potato", "vegetable")));
        assertEquals(1L, donor.orElseThrow().foodId());
    }

    @Test
    void noOverlapMeansNoDonor() {
        assertTrue(BorrowedGiResolver.findDonor("chicken breast", "meat",
                List.of(m(1, "chickpeas", "legume"))).isEmpty());
    }

    @Test
    void belowThresholdMeansNoDonor() {
        // Jaccard 1/3 < 0.5
        assertTrue(BorrowedGiResolver.findDonor("sweet potato", null,
                List.of(m(1, "potato salad", null))).isEmpty());
    }

    @Test
    void categoryBreaksTie() {
        Match a = m(1, "rice white", "dairy");
        Match b = m(2, "rice brown", "grain");
        Optional<Match> donor = BorrowedGiResolver.findDonor("rice", "grain", List.of(a, b));
        // both Jaccard 0.5; category bonus picks grain
        assertEquals(2L, donor.orElseThrow().foodId());
    }

    @Test
    void equalScoresPreferLowerFoodId() {
        Optional<Match> donor = BorrowedGiResolver.findDonor("rice", null,
                List.of(m(7, "rice white", null), m(3, "rice brown", null)));
        assertEquals(3L, donor.orElseThrow().foodId());
    }

    @Test
    void onlyMeasuredOrLegacyCandidatesQualify() {
        Match borrowed = new Match(1, "carrot", null, 10, 1, 1, 1, 50, 40.0, "borrowed", "s", "x", null, 100);
        assertTrue(BorrowedGiResolver.findDonor("carrot", null, List.of(borrowed)).isEmpty());
    }
}
