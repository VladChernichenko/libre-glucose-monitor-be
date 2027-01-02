package che.glucosemonitorbe.service;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.UserGlucoseSyncState;
import che.glucosemonitorbe.dto.NightscoutEntryDto;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.sync.SyncOutcome;
import che.glucosemonitorbe.sync.SyncResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class NightscoutSyncServiceTest {

    private static final int ENTRY_COUNT = 100;
    private static final int PAGE_SIZE = 3;
    private static final int MAX_PAGES = 5;
    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private NightScoutIntegration integration;
    private CgmReadingService cgmReadingService;
    private UserGlucoseSyncStateService stateService;
    private NightscoutSyncService service;
    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        integration = Mockito.mock(NightScoutIntegration.class);
        cgmReadingService = Mockito.mock(CgmReadingService.class);
        stateService = Mockito.mock(UserGlucoseSyncStateService.class);
        service = new NightscoutSyncService(integration, cgmReadingService, stateService, ENTRY_COUNT,
                PAGE_SIZE, MAX_PAGES, Duration.ofDays(14), Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private void stateWithLastSeen(Long lastSeen) {
        when(stateService.getOrCreate(userId)).thenReturn(
                UserGlucoseSyncState.builder().userId(userId).lastSeenEntryTimestamp(lastSeen).build());
    }

    private static NightscoutEntryDto entry(Long date) {
        NightscoutEntryDto e = new NightscoutEntryDto();
        e.setDate(date);
        return e;
    }

    private void verifyNoMarks() {
        verify(stateService).getOrCreate(userId);
        verifyNoMoreInteractions(stateService);
    }

    @Test
    void newerEntry_returnsNewData() {
        stateWithLastSeen(1000L);
        List<NightscoutEntryDto> entries = List.of(entry(1500L), entry(2000L), entry(null));
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(entries);

        SyncResult result = service.syncUser(userId);

        assertEquals(SyncOutcome.NEW_DATA, result.outcome());
        assertEquals(2000L, result.newestTimestamp());
        verify(cgmReadingService).storeChartData(userId, entries, CgmReading.DataSource.NIGHTSCOUT);
        verifyNoMarks();
    }

    @Test
    void sameNewest_returnsNoChange() {
        stateWithLastSeen(2000L);
        List<NightscoutEntryDto> entries = List.of(entry(2000L));
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(entries);

        SyncResult result = service.syncUser(userId);

        assertEquals(SyncOutcome.NO_CHANGE, result.outcome());
        verify(cgmReadingService).storeChartData(userId, entries, CgmReading.DataSource.NIGHTSCOUT);
        verifyNoMarks();
    }

    @Test
    void emptyEntries_returnsNoChange() {
        stateWithLastSeen(null);
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(List.of());

        SyncResult result = service.syncUser(userId);

        assertEquals(SyncOutcome.NO_CHANGE, result.outcome());
        verifyNoMarks();
    }

    @Test
    void integrationThrows_returnsError() {
        stateWithLastSeen(1000L);
        when(integration.getGlucoseEntries(eq(userId), anyInt())).thenThrow(new RuntimeException("429 Too Many Requests"));

        SyncResult result = service.syncUser(userId);

        assertEquals(SyncOutcome.ERROR, result.outcome());
        verifyNoMarks();
        Mockito.verifyNoInteractions(cgmReadingService);
    }

    /** {@code n} entries 5 min apart, newest first (Nightscout's order), the newest at {@code newest}. */
    private static List<NightscoutEntryDto> window(long newest, int n) {
        List<NightscoutEntryDto> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(entry(newest - i * 5 * MIN));
        }
        return out;
    }

    @Test
    void fullWindowNewerThanLastSeen_refillsGapPageByPage() {
        // Last seen 24 h ago; the 100-entry window only reaches back ~8 h.
        long lastSeen = NOW - 24 * 60 * MIN;
        stateWithLastSeen(lastSeen);
        List<NightscoutEntryDto> recent = window(NOW, ENTRY_COUNT);
        long oldestInWindow = NOW - (ENTRY_COUNT - 1) * 5 * MIN;
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(recent);
        List<NightscoutEntryDto> page1 = window(oldestInWindow - 5 * MIN, PAGE_SIZE);
        long page1Oldest = oldestInWindow - PAGE_SIZE * 5 * MIN;
        List<NightscoutEntryDto> page2 = window(page1Oldest - 5 * MIN, 2);
        when(integration.getGlucoseEntriesBetween(userId, lastSeen, oldestInWindow, PAGE_SIZE)).thenReturn(page1);
        when(integration.getGlucoseEntriesBetween(userId, lastSeen, page1Oldest, PAGE_SIZE)).thenReturn(page2);

        SyncResult result = service.syncUser(userId);

        assertEquals(SyncOutcome.NEW_DATA, result.outcome());
        assertEquals(NOW, result.newestTimestamp());
        verify(cgmReadingService).storeChartData(userId, page1, CgmReading.DataSource.NIGHTSCOUT);
        verify(cgmReadingService).storeChartData(userId, page2, CgmReading.DataSource.NIGHTSCOUT);
        verify(integration, times(2)).getGlucoseEntriesBetween(eq(userId), anyLong(), anyLong(), anyInt());
    }

    @Test
    void gapOlderThanMaxAge_refillsOnlyBackToMaxAge() {
        long lastSeen = NOW - Duration.ofDays(30).toMillis();
        stateWithLastSeen(lastSeen);
        List<NightscoutEntryDto> recent = window(NOW, ENTRY_COUNT);
        long oldestInWindow = NOW - (ENTRY_COUNT - 1) * 5 * MIN;
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(recent);
        long floor = NOW - Duration.ofDays(14).toMillis();
        when(integration.getGlucoseEntriesBetween(userId, floor, oldestInWindow, PAGE_SIZE)).thenReturn(List.of());

        service.syncUser(userId);

        verify(integration).getGlucoseEntriesBetween(userId, floor, oldestInWindow, PAGE_SIZE);
    }

    @Test
    void windowReachesLastSeen_noRefill() {
        long lastSeen = NOW - 60 * MIN;
        stateWithLastSeen(lastSeen);
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(window(NOW, ENTRY_COUNT));

        service.syncUser(userId);

        verify(integration, never()).getGlucoseEntriesBetween(any(), anyLong(), any(), anyInt());
    }

    @Test
    void windowNotFull_noRefill() {
        stateWithLastSeen(NOW - 24 * 60 * MIN);
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(window(NOW, 10));

        service.syncUser(userId);

        verify(integration, never()).getGlucoseEntriesBetween(any(), anyLong(), any(), anyInt());
    }

    @Test
    void firstSync_noRefill() {
        stateWithLastSeen(null);
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(window(NOW, ENTRY_COUNT));

        assertEquals(SyncOutcome.NEW_DATA, service.syncUser(userId).outcome());
        verify(integration, never()).getGlucoseEntriesBetween(any(), anyLong(), any(), anyInt());
    }

    @Test
    void refillFails_returnsErrorSoLastSeenStays() {
        stateWithLastSeen(NOW - 24 * 60 * MIN);
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(window(NOW, ENTRY_COUNT));
        when(integration.getGlucoseEntriesBetween(eq(userId), anyLong(), any(), anyInt()))
                .thenThrow(new RuntimeException("503"));

        assertEquals(SyncOutcome.ERROR, service.syncUser(userId).outcome());
        verify(cgmReadingService).storeChartData(eq(userId), anyList(), eq(CgmReading.DataSource.NIGHTSCOUT));
    }

    @Test
    void refillStopsAtMaxPages() {
        stateWithLastSeen(NOW - Duration.ofDays(10).toMillis());
        when(integration.getGlucoseEntries(userId, ENTRY_COUNT)).thenReturn(window(NOW, ENTRY_COUNT));
        // Every page is full and steps back 15 min, so only the page cap ends the loop.
        when(integration.getGlucoseEntriesBetween(eq(userId), anyLong(), any(), eq(PAGE_SIZE)))
                .thenAnswer(inv -> window((Long) inv.getArgument(2) - 5 * MIN, PAGE_SIZE));

        service.syncUser(userId);

        verify(integration, times(MAX_PAGES)).getGlucoseEntriesBetween(eq(userId), anyLong(), any(), anyInt());
    }
}
