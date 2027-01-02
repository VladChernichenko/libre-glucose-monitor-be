package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.service.CgmReadingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Deletes CGM readings older than {@code app.cgm-retention.days} (180 by default) once a day.
 *
 * <p>180 days leaves room over the longest readers of {@code cgm_readings}: the forecast history
 * and the chat's meal episodes read up to 90 days back, the twin calibration 30 days, and replay
 * exports for backtests want months. {@code days <= 0} keeps everything.</p>
 */
@Slf4j
@Component
public class CgmRetentionScheduler {

    private final CgmReadingService readings;
    private final int retentionDays;
    private final Clock clock;

    @Autowired
    public CgmRetentionScheduler(CgmReadingService readings,
                                 @Value("${app.cgm-retention.days:180}") int retentionDays) {
        this(readings, retentionDays, Clock.systemUTC());
    }

    CgmRetentionScheduler(CgmReadingService readings, int retentionDays, Clock clock) {
        this.readings = readings;
        this.retentionDays = retentionDays;
        this.clock = clock;
    }

    @Scheduled(cron = "${app.cgm-retention.cron:0 15 3 * * *}", zone = "UTC")
    public void deleteOldReadings() {
        if (retentionDays <= 0) return;
        Instant cutoff = clock.instant().minus(Duration.ofDays(retentionDays));
        try {
            int deleted = readings.cleanupOldData(cutoff);
            log.info("CgmRetentionScheduler: deleted {} readings taken before {} ({} days kept)",
                    deleted, cutoff, retentionDays);
        } catch (Exception e) {
            log.warn("CgmRetentionScheduler: cleanup failed: {}", e.getMessage(), e);
        }
    }
}
