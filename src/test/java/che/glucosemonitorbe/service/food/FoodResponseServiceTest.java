package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FoodResponseServiceTest {

    private static final UUID USER = UUID.randomUUID();

    private UserFoodResponseRepository repo;
    private FoodCatalog catalog;
    private FeatureToggleConfig toggles;
    private FoodResponseService service;

    @BeforeEach
    void setUp() {
        repo = mock(UserFoodResponseRepository.class);
        catalog = mock(FoodCatalog.class);
        toggles = new FeatureToggleConfig();
        toggles.setPersonalFoodResponseEnabled(true);
        toggles.setGammaAbsorptionEnabled(true);
        toggles.setNutritionAwarePredictionEnabled(true);
        service = new FoodResponseService(repo, toggles, catalog, new ObjectMapper());
    }

    private static UserFoodResponse row(long foodId, FoodStatus status, double speed, double strength) {
        return UserFoodResponse.builder().userId(USER).foodId(foodId).absorptionModel("GAMMA")
                .speedScale(speed).strengthScale(strength).cleanMeals(4).status(status).build();
    }

    private void applied(UserFoodResponse... rows) {
        when(repo.findByUserIdAndStatusAndAbsorptionModel(USER, FoodStatus.APPLIED, "GAMMA"))
                .thenReturn(List.of(rows));
    }

    private static CarbsEntry entry(FoodShare... shares) {
        return CarbsEntry.builder().carbs(40.0).foodShares(List.of(shares)).build();
    }

    @Test
    void switchOffAppliesNothing() {
        toggles.setPersonalFoodResponseEnabled(false);
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        List<CarbsEntry> entries = List.of(entry(new FoodShare("7", 30)));
        service.applyTo(USER, entries);
        assertThat(entries.get(0).getFoodStrengthScale()).isNull();
        assertThat(entries.get(0).getFoodSpeedScale()).isNull();
        verify(repo, never()).findByUserIdAndStatusAndAbsorptionModel(any(), any(), anyString());
    }

    @Test
    void noAppliedFactorLeavesEntryUntouched() {
        applied(row(9, FoodStatus.APPLIED, 1.2, 1.4));
        List<CarbsEntry> entries = List.of(entry(new FoodShare("7", 30)));
        service.applyTo(USER, entries);
        assertThat(entries.get(0).getFoodSpeedScale()).isNull();
        assertThat(entries.get(0).getFoodStrengthScale()).isNull();
    }

    @Test
    void gammaOffIgnoresFoodRows() {
        toggles.setGammaAbsorptionEnabled(false);
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        assertThat(service.appliedFactors(USER)).isEmpty();
        verify(repo, never()).findByUserIdAndStatusAndAbsorptionModel(any(), any(), anyString());
    }

    @Test
    void nutritionAwareOffAppliesNothing() {   // R15: without it the live forecast carries no food shares
        toggles.setNutritionAwarePredictionEnabled(false);
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        List<CarbsEntry> entries = List.of(entry(new FoodShare("7", 30)));

        service.applyTo(USER, entries);

        assertThat(entries.get(0).getFoodSpeedScale()).isNull();
        assertThat(entries.get(0).getFoodStrengthScale()).isNull();
        assertThat(service.appliedFactors(USER)).isEmpty();
        assertThat(service.mainAppliedFood(USER, List.of(item("Rice", 7L, 40)))).isEmpty();
        verify(repo, never()).findByUserIdAndStatusAndAbsorptionModel(any(), any(), anyString());
    }

    @Test
    void aRepositoryFailureLeavesTheForecastWithoutFactors() {   // C6: never reaches the live forecast
        when(repo.findByUserIdAndStatusAndAbsorptionModel(USER, FoodStatus.APPLIED, "GAMMA"))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));
        List<CarbsEntry> entries = List.of(entry(new FoodShare("7", 30)), entry(new FoodShare("8", 30)));

        org.assertj.core.api.Assertions.assertThatCode(() -> service.applyTo(USER, entries))
                .doesNotThrowAnyException();

        assertThat(entries).allSatisfy(e -> {
            assertThat(e.getFoodSpeedScale()).isNull();
            assertThat(e.getFoodStrengthScale()).isNull();
        });
    }

    @Test
    void appliesOnlyAppliedRowsOfCurrentModel() {
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        List<CarbsEntry> entries = List.of(entry(new FoodShare("7", 30), new FoodShare("8", 10)));
        service.applyTo(USER, entries);
        assertThat(entries.get(0).getFoodStrengthScale()).isCloseTo(0.75 * 1.4 + 0.25, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(entries.get(0).getFoodSpeedScale()).isCloseTo(Math.exp(0.75 * Math.log(1.2)), org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void factorsAreCachedUntilInvalidated() {
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        service.appliedFactors(USER);
        service.appliedFactors(USER);
        verify(repo, org.mockito.Mockito.times(1))
                .findByUserIdAndStatusAndAbsorptionModel(USER, FoodStatus.APPLIED, "GAMMA");
        service.invalidate(USER);
        service.appliedFactors(USER);
        verify(repo, org.mockito.Mockito.times(2))
                .findByUserIdAndStatusAndAbsorptionModel(USER, FoodStatus.APPLIED, "GAMMA");
    }

    private static NutritionSnapshot.FoodMassBreakdown item(String label, Long id, double carbs) {
        NutritionSnapshot.FoodMassBreakdown b = new NutritionSnapshot.FoodMassBreakdown();
        b.setLabel(label);
        b.setFoodId(id);
        b.setCarbs(carbs);
        return b;
    }

    @Test
    void mainAppliedFoodNeeds60Percent() {
        applied(row(7, FoodStatus.APPLIED, 1.2, 1.4));
        var main = service.mainAppliedFood(USER, List.of(item("Rice", 7L, 30), item("Beans", 8L, 10)));
        assertThat(main).isPresent();
        assertThat(main.get().foodId()).isEqualTo(7L);
        assertThat(main.get().label()).isEqualTo("Rice");
        assertThat(main.get().cleanMeals()).isEqualTo(4);
        assertThat(main.get().factor()).isEqualTo(new FoodFactor(1.2, 1.4));
        assertThat(service.mainAppliedFood(USER, List.of(item("Rice", 7L, 20), item("Beans", 8L, 20)))).isEmpty();
        assertThat(service.mainAppliedFood(USER, List.of(item("Beans", 8L, 40)))).isEmpty();
    }

    @Test
    void legacySingleNameResolvesByExactMatchOnly() {
        NutritionSnapshot snap = new NutritionSnapshot();
        snap.setNormalizedFoods(List.of("white rice"));
        Note note = new Note();
        note.setCarbs(45.0);
        note.setNutritionProfile(json(snap));
        when(catalog.findExact("white rice")).thenReturn(new FoodCatalog.Match(7, "Rice", "c", 28, 0, 2, 0, 130,
                null, null, null, null, null, 150));
        assertThat(service.sharesOf(note)).containsExactly(new FoodShare("7", 45.0));

        when(catalog.findExact("white rice")).thenReturn(null);
        assertThat(service.sharesOf(note)).isEmpty();

        note.setNutritionProfile("{not json");
        assertThat(service.sharesOf(note)).isEmpty();

        snap.setNormalizedFoods(List.of("a", "b"));
        note.setNutritionProfile(json(snap));
        assertThat(service.sharesOf(note)).isEmpty();
    }

    private static String json(NutritionSnapshot s) {
        try {
            return new ObjectMapper().writeValueAsString(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
