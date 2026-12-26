package che.glucosemonitorbe.assistant.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HitRateServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-30T12:00:00Z");
    private static final UUID USER = UUID.randomUUID();

    @Mock ForecastSnapshotRepository repository;
    @InjectMocks HitRateService service;

    private ForecastSnapshot snap(Boolean h60, Boolean h120, Boolean h240) {
        ForecastSnapshot s = new ForecastSnapshot();
        s.setUserId(USER);
        s.setMadeAt(NOW.minus(Duration.ofDays(1)));
        s.setCheck60Hit(h60);
        s.setCheck120Hit(h120);
        s.setCheck240Hit(h240);
        return s;
    }

    /** {@code n} snapshots of each kind. */
    private static List<ForecastSnapshot> times(int n, ForecastSnapshot... kinds) {
        java.util.ArrayList<ForecastSnapshot> out = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) out.addAll(List.of(kinds));
        return out;
    }

    @Test
    void hitRateUses60And120Only() {
        // 5 x (2 hits) + 5 x (1 hit of 2) = 15 of 20; the +240 misses don't count.
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(times(5, snap(true, true, false), snap(true, false, false)));
        HitRateService.HitRate r = service.hitRate(USER, NOW);
        assertThat(r.hits()).isEqualTo(15);
        assertThat(r.checks()).isEqualTo(20);
        assertThat(r.percent()).isEqualTo(75.0);
        assertThat(r.minChecks()).isEqualTo(HitRateService.MIN_CHECKS);
    }

    @Test
    void newUser_twoHitsOfTwo_noPercentYet() {
        // The Dec 26 "Twin 100%" for a new user: one snapshot, both checks landed.
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(List.of(snap(true, true, null)));
        HitRateService.HitRate r = service.hitRate(USER, NOW);
        assertThat(r.hits()).isEqualTo(2);
        assertThat(r.checks()).isEqualTo(2);
        assertThat(r.percent()).isNull();
        assertThat(r.minChecks()).isEqualTo(20);
    }

    @Test
    void percentAppearsAtExactlyMinChecks() {
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(add(times(9, snap(true, true, null)), snap(true, null, null)));
        assertThat(service.hitRate(USER, NOW).checks()).isEqualTo(19);
        assertThat(service.hitRate(USER, NOW).percent()).isNull();

        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(add(times(9, snap(true, true, null)), snap(true, false, null)));
        assertThat(service.hitRate(USER, NOW).checks()).isEqualTo(20);
        assertThat(service.hitRate(USER, NOW).percent()).isEqualTo(95.0);
    }

    private static List<ForecastSnapshot> add(List<ForecastSnapshot> list, ForecastSnapshot extra) {
        java.util.ArrayList<ForecastSnapshot> out = new java.util.ArrayList<>(list);
        out.add(extra);
        return out;
    }

    @Test
    void noChecksGivesNullPercent() {
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(List.of(snap(null, null, null)));
        HitRateService.HitRate r = service.hitRate(USER, NOW);
        assertThat(r.checks()).isZero();
        assertThat(r.percent()).isNull();
    }

    @Test
    void windowIs14Days() {
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(List.of());
        service.hitRate(USER, NOW);
        org.mockito.Mockito.verify(repository).findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(
                USER, NOW.minus(Duration.ofDays(14)));
    }

    @Test
    void excludedNotCountedByQuery() {
        // Exclusion is applied by the repository query (ExcludedFalse); the service must also not
        // count an excluded row that slips through.
        ForecastSnapshot ex = snap(true, true, true);
        ex.setExcluded(true);
        when(repository.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(USER), any()))
                .thenReturn(List.of(ex, snap(false, false, null)));
        HitRateService.HitRate r = service.hitRate(USER, NOW);
        assertThat(r.checks()).isEqualTo(2);
        assertThat(r.hits()).isZero();
    }
}
