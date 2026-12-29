package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationEvaluator;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** Evaluates the running coefficient verifications hourly, so the hypo guard reacts within the hour. */
@Slf4j
@Component
@RequiredArgsConstructor
public class CoefficientVerificationScheduler {

    private final CoefficientVerificationRepository repository;
    private final CoefficientVerificationEvaluator evaluator;
    private final FeatureToggleConfig featureToggleConfig;

    @Scheduled(cron = "0 30 * * * *", zone = "UTC")
    public void evaluateRunning() {
        if (!featureToggleConfig.isCoefficientVerificationEnabled()) return;
        for (CoefficientVerification v : repository.findByStatus(Status.RUNNING)) {
            try {
                evaluator.evaluate(v, LocalDateTime.now());
            } catch (Exception e) {
                log.warn("Coefficient verification {} could not be evaluated: {}", v.getId(), e.getMessage(), e);
            }
        }
    }
}
