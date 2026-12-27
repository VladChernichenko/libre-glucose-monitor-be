package che.glucosemonitorbe.assistant.snapshot;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HorizonAccuracyServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");
    private static final UUID USER = UUID.randomUUID();

    private final ForecastSnapshotRepository snapshots = mock(ForecastSnapshotRepository.class);
    private final CgmReadingRepository readings = mock(CgmReadingRepository.class);
    private final HorizonAccuracyService service =
            new HorizonAccuracyService(snapshots, readings, new ObjectMapper());

    /**
     * {@code count} forecasts, one per day slot, over a CGM flat at 6.0 mmol/L. The first {@code good}
     * say 6.0 at every horizon up to {@code goodUntil}; everything else says 15.0, a clear miss.
     */
    private void history(int count, int good, int goodUntil) {
        List<ForecastSnapshot> all = new ArrayList<>();
        List<CgmReading> cgm = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Instant madeAt = NOW.minus(Duration.ofHours(6L * (count - i)));
            StringBuilder points = new StringBuilder("[");
            for (int m = 5; m <= 240; m += 5) {
                double v = i < good && m <= goodUntil ? 6.0 : 15.0;
                points.append(m > 5 ? "," : "").append("{\"minute\":").append(m).append(",\"mmol\":").append(v).append('}');
                CgmReading r = new CgmReading();
                r.setUserId(USER);
                r.setSgv(108);
                r.setDateTimestamp(madeAt.plus(Duration.ofMinutes(m)).toEpochMilli());
                cgm.add(r);
            }
            ForecastSnapshot s = new ForecastSnapshot();
            s.setUserId(USER);
            s.setMadeAt(madeAt);
            s.setPoints(points.append(']').toString());
            all.add(s);
        }
        when(snapshots.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any())).thenReturn(all);
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(USER), anyLong(), anyLong()))
                .thenReturn(cgm);
    }

    @Test
    void onlyTheHalfHourIsReliable() {
        history(20, 14, 30); // 70 % at 30 min, 0 % beyond
        assertThat(service.reliableMinutes(USER, NOW, 0.6, 20)).isEqualTo(30);
    }

    @Test
    void reachesAsFarAsTheForecastsKeepHitting() {
        history(20, 20, 120);
        assertThat(service.reliableMinutes(USER, NOW, 0.6, 20)).isEqualTo(120);
    }

    @Test
    void exactlySixtyPercentIsNotEnough() {
        history(20, 12, 240);
        assertThat(service.reliableMinutes(USER, NOW, 0.6, 20)).isZero();
    }

    @Test
    void tooFewChecksShowNothing() {
        history(19, 19, 240);
        assertThat(service.reliableMinutes(USER, NOW, 0.6, 20)).isZero();
    }
}
