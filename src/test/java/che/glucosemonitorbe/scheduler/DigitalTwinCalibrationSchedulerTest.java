package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.food.FoodResponseCalibrationService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The nightly run fits the twin first, then the food factors on it; each survives the other failing. */
class DigitalTwinCalibrationSchedulerTest {

    private final DigitalTwinCalibrationService twin = mock(DigitalTwinCalibrationService.class);
    private final FoodResponseCalibrationService food = mock(FoodResponseCalibrationService.class);
    private final DigitalTwinCalibrationScheduler scheduler = new DigitalTwinCalibrationScheduler(twin, food);

    @Test
    void foodCalibrationRunsAfterTheTwin() {
        scheduler.recalibrateAll();
        InOrder order = inOrder(twin, food);
        order.verify(twin).calibrateAllRealUsers();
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
    }
}
