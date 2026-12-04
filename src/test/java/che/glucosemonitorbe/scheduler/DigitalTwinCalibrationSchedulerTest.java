package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.food.FoodResponseCalibrationService;
import che.glucosemonitorbe.service.food.MealOutcomeRecorder;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The nightly run fits the twin first, then records the meal outcomes (with the food status they were
 * eaten under), then refits the food factors on the new twin; each survives the others failing.
 */
class DigitalTwinCalibrationSchedulerTest {

    private final DigitalTwinCalibrationService twin = mock(DigitalTwinCalibrationService.class);
    private final FoodResponseCalibrationService food = mock(FoodResponseCalibrationService.class);
    private final MealOutcomeRecorder outcomes = mock(MealOutcomeRecorder.class);
    private final DigitalTwinCalibrationScheduler scheduler = new DigitalTwinCalibrationScheduler(twin, food, outcomes);

    @Test
    void outcomesAreRecordedBeforeTonightsFoodRefit() {
        scheduler.recalibrateAll();
        InOrder order = inOrder(twin, food, outcomes);
        order.verify(twin).calibrateAllRealUsers();
        order.verify(outcomes).recordAllRealUsers(any());
        order.verify(food).calibrateAllRealUsers();
    }

    @Test
    void aTwinFailureStillRunsFoodCalibration() {
        when(twin.calibrateAllRealUsers()).thenThrow(new IllegalStateException("twin down"));
        assertThatCode(scheduler::recalibrateAll).doesNotThrowAnyException();
        verify(food).calibrateAllRealUsers();
    }

    @Test
    void aFoodFailureDoesNotEscape() {
        when(food.calibrateAllRealUsers()).thenThrow(new IllegalStateException("food down"));
        assertThatCode(scheduler::recalibrateAll).doesNotThrowAnyException();
        verify(outcomes).recordAllRealUsers(any());
    }

    @Test
    void anOutcomeFailureStillRunsFoodCalibration() {
        when(outcomes.recordAllRealUsers(any())).thenThrow(new IllegalStateException("outcomes down"));
        assertThatCode(scheduler::recalibrateAll).doesNotThrowAnyException();
        verify(food).calibrateAllRealUsers();
    }
}
