package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.repository.UserDataSourceConfigRepository;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import che.glucosemonitorbe.sync.SyncOutcome;
import che.glucosemonitorbe.sync.SyncResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdleLibreKeepAliveSchedulerTest {

    private final UUID idle = UUID.randomUUID();
    private UserDataSourceConfigRepository repository;
    private LibreLinkUpSyncService syncService;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        repository = mock(UserDataSourceConfigRepository.class);
        syncService = mock(LibreLinkUpSyncService.class);
        clock = new MutableClock(Instant.parse("2027-01-02T10:00:00Z"));
        when(repository.findInactiveLibreUserIdsWithCredentials()).thenReturn(List.of(idle));
        when(syncService.syncUser(any(), anyBoolean())).thenReturn(SyncResult.of(SyncOutcome.NO_CHANGE));
    }

    private IdleLibreKeepAliveScheduler scheduler(Duration interval) {
        return new IdleLibreKeepAliveScheduler(repository, syncService, interval, clock);
    }

    @Test
    void syncsIdleUserOncePerInterval() {
        IdleLibreKeepAliveScheduler s = scheduler(Duration.ofHours(6));

        s.syncIdleUsers();
        clock.advance(Duration.ofHours(5));
        s.syncIdleUsers();
        verify(syncService, times(1)).syncUser(idle, false);

        clock.advance(Duration.ofHours(1));
        s.syncIdleUsers();
        verify(syncService, times(2)).syncUser(idle, false);
    }

    @Test
    void zeroIntervalSwitchesItOff() {
        scheduler(Duration.ZERO).syncIdleUsers();

        verify(syncService, never()).syncUser(any(), anyBoolean());
        verify(repository, never()).findInactiveLibreUserIdsWithCredentials();
    }

    @Test
    void oneFailingUserDoesNotStopTheOthers() {
        UUID other = UUID.randomUUID();
        when(repository.findInactiveLibreUserIdsWithCredentials()).thenReturn(List.of(idle, other));
        when(syncService.syncUser(idle, false)).thenThrow(new RuntimeException("boom"));

        scheduler(Duration.ofHours(6)).syncIdleUsers();

        verify(syncService).syncUser(other, false);
    }

    @Test
    void userWhoLeftTheIdleListIsSyncedAgainWhenBack() {
        IdleLibreKeepAliveScheduler s = scheduler(Duration.ofHours(6));
        s.syncIdleUsers();

        // The user came back (active, so not listed), then went idle again an hour later.
        when(repository.findInactiveLibreUserIdsWithCredentials()).thenReturn(List.of());
        s.syncIdleUsers();
        when(repository.findInactiveLibreUserIdsWithCredentials()).thenReturn(List.of(idle));
        clock.advance(Duration.ofHours(1));
        s.syncIdleUsers();

        verify(syncService, times(2)).syncUser(idle, false);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
