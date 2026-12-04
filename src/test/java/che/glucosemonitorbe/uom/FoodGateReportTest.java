package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.hovorka.learning.AnchorSample;
import che.glucosemonitorbe.hovorka.learning.DigitalTwinCalibrator;
import che.glucosemonitorbe.hovorka.learning.PredictionUncertaintyModel;
import che.glucosemonitorbe.hovorka.learning.Regime;
import che.glucosemonitorbe.hovorka.learning.ResidualBiasModel;
import che.glucosemonitorbe.hovorka.learning.TwinScales;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.FoodFit;
import che.glucosemonitorbe.hovorka.learning.food.FoodResponseLearner.HeldOut;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.uom.FoodGateReport.Dish;
import che.glucosemonitorbe.uom.FoodGateReport.SubjectResult;
import che.glucosemonitorbe.uom.FoodGateReport.ValDish;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FoodGateReportTest {

    private static final String RICE = T1dUomDataset.FOOD_KEY_PREFIX + "rice";

    private static AnchorSample sample(int horizon, double predicted, double actual) {
        return new AnchorSample(horizon, predicted, actual, actual, Regime.MEAL, 12);
    }

    /** A twin result; {@code maeBaseline} NaN means the twin was not scored. */
    private static DigitalTwinCalibrator.Result twin(double maeBaseline) {
        return new DigitalTwinCalibrator.Result(TwinScales.neutral(), ResidualBiasModel.neutral(),
                PredictionUncertaintyModel.populationDefault(), maeBaseline, maeBaseline, 10, 10, false, "LOW", "test");
    }

    /** A held-out meal scored at catalog only: it has no catalog/personal peak pair. */
    private static HeldOut unpairedMeal() {
        return new HeldOut(0L, List.of(sample(30, 7.0, 6.0)), List.of());
    }

    private static FoodFit fit(FoodStatus status, List<HeldOut> heldOut) {
        return new FoodFit(RICE, new FoodFactor(1.0, 1.0), 3, 1.0, 0.8, status, heldOut);
    }

    private static SubjectResult subject(String id, double twinMae, List<Dish> dishes, List<ValDish> line1) {
        List<AnchorSample> val = List.of(sample(30, 7.0, 6.0));
        return new SubjectResult(id, 1000, twin(twinMae), 5, 3, dishes, val, val, line1);
    }

    /** The first line after {@code header} that starts with {@code prefix}. */
    private static String rowAfter(String report, String header, String prefix) {
        String rest = report.substring(report.indexOf(header));
        return rest.lines().filter(l -> l.startsWith(prefix)).findFirst().orElseThrow();
    }

    @Test
    void peakAndTimeToPeakMeansWithoutAPairedMealPrintNa() {   // C14: no 0/0 -> "NaN->NaN"
        Dish dish = new Dish(RICE, false, null, 3, 3, fit(FoodStatus.NOT_BETTER, List.of(unpairedMeal())));
        ValDish val = new ValDish(RICE, 1, List.of(unpairedMeal()));

        String report = FoodGateReport.render(List.of(subject("s1", 1.0, List.of(dish), List.of(val))),
                List.of(), false, false);

        assertThat(rowAfter(report, "-- per repeated dish", "s1")).matches(".*n/a\\s+n/a$");
        assertThat(rowAfter(report, "-- rows:", "pooled")).matches(".*n/a\\s+n/a$");
        assertThat(rowAfter(report, "-- line 1:", "s1")).matches(".*n/a\\s+n/a$");
    }

    @Test
    void lineThreeIsNotJudgedWithoutAnAppliedMatchedDishInAScoredSubject() {
        // s1 is scored but has no APPLIED matched dish; s2's APPLIED dish is outside line 3 (twin not scored).
        Dish notApplied = new Dish(RICE, true, 70.0, 3, 3, fit(FoodStatus.NOT_BETTER, List.of()));
        Dish applied = new Dish(RICE, true, 70.0, 3, 3, fit(FoodStatus.APPLIED, List.of()));

        String report = FoodGateReport.render(List.of(subject("s1", 1.0, List.of(notApplied), List.of()),
                subject("s2", Double.NaN, List.of(applied), List.of())), List.of(), true, false);

        assertThat(report).contains("GATE C: NOT JUDGED - line 3").doesNotContain("GATE C: PASS - line 3");
        assertThat(report).contains("Gate C overall: NOT JUDGED");
    }

    @Test
    void lineThreeIsJudgedWithAnAppliedMatchedDishInAScoredSubject() {
        Dish applied = new Dish(RICE, true, 70.0, 3, 3, fit(FoodStatus.APPLIED, List.of()));

        String report = FoodGateReport.render(List.of(subject("s1", 1.0, List.of(applied), List.of())),
                List.of(), true, false);

        assertThat(report).contains("GATE C: PASS - line 3");
    }
}
