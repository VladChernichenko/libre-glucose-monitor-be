package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.service.CgmReadingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class CgmRetentionSchedulerTest {

    private static final Instant NOW = Instant.parse("2027-01-02T03:15:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final CgmReadingService readings = mock(CgmReadingService.class);

    @Test
    @DisplayName("deletes readings taken more than the retention period ago")
    void deletesBeforeTheCutoff() {
        new CgmRetentionScheduler(readings, 180, CLOCK).deleteOldReadings();

        verify(readings).cleanupOldData(Instant.parse("2026-07-06T03:15:00Z"));
    }

    @Test
    @DisplayName("0 days keeps everything")
    void zeroKeepsEverything() {
        new CgmRetentionScheduler(readings, 0, CLOCK).deleteOldReadings();

        verify(readings, never()).cleanupOldData(any());
    }

    @Test
    @DisplayName("a failed delete is logged, not thrown into the scheduler")
    void aFailureDoesNotEscape() {
        doThrow(new RuntimeException("db down")).when(readings).cleanupOldData(any());

        new CgmRetentionScheduler(readings, 180, CLOCK).deleteOldReadings();
    }
}
