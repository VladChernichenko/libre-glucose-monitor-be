package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.service.food.FoodResponseCalibrationService;
import che.glucosemonitorbe.service.food.MealOutcomeRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Nightly re-calibration of every real user's digital twin. Runs off-peak (03:15 local) since a full
 * per-user fit replays the ODE many times; the {@link DigitalTwinCalibrationService} itself is a
 * no-op when the {@code digital-twin-enabled} feature flag is off. Seed (AZT1D dataset) users are
 * excluded by {@link DigitalTwinCalibrationService#calibrateAllRealUsers()}. After the twin, each meal's
 * real outcome is recorded ({@link MealOutcomeRecorder}, a no-op unless switch C is on) BEFORE tonight's
 * food refit, so a meal is stored with the food status it was eaten under (R26); then the per-food factors
 * are refitted on the twin's newly applied scales ({@link FoodResponseCalibrationService}, also switch C).
 * Each step runs even when another fails.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DigitalTwinCalibrationScheduler {

    private final DigitalTwinCalibrationService calibrationService;
    private final FoodResponseCalibrationService foodCalibration;
    private final MealOutcomeRecorder outcomes;

    @Scheduled(cron = "${app.digital-twin.cron:0 15 3 * * *}")
    public void recalibrateAll() {
        log.debug("DigitalTwinCalibrationScheduler: starting nightly recalibration");
        try {
            calibrationService.calibrateAllRealUsers();
        } catch (Exception e) {
            log.error("DigitalTwinCalibrationScheduler failed: {}", e.getMessage(), e);
        }
        try {
            outcomes.recordAllRealUsers(Instant.now());
        } catch (Exception e) {
            log.error("DigitalTwinCalibrationScheduler meal outcome recording failed: {}", e.getMessage(), e);
        }
        try {
            foodCalibration.calibrateAllRealUsers();
        } catch (Exception e) {
            log.error("DigitalTwinCalibrationScheduler food calibration failed: {}", e.getMessage(), e);
        }
    }
}
