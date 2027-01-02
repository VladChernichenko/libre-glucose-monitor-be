package che.glucosemonitorbe.service;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.UserGlucoseSyncState;
import che.glucosemonitorbe.dto.NightscoutEntryDto;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.sync.SyncResult;
import che.glucosemonitorbe.sync.SyncOutcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.LongStream;

/**
 * Fetches and stores one user's Nightscout entries and reports what happened.
 * Writes no sync state: the caller decides {@code next_poll_at}.
 *
 * <p>Each sync reads the newest {@code entry-count} entries. When all of them are newer than the
 * last entry seen, the sync missed more than that window (backend down, user inactive), and the
 * hole between the last entry seen and the window is read page by page with a date range, at most
 * {@code backfill-max-age} back.
 */
@Slf4j
@Service
public class NightscoutSyncService {

    private final NightScoutIntegration nightScoutIntegration;
    private final CgmReadingService cgmReadingService;
    private final UserGlucoseSyncStateService syncStateService;
    private final int entryCount;
    private final int backfillPageSize;
    private final int backfillMaxPages;
    private final Duration backfillMaxAge;
    private final Clock clock;

    @Autowired
    public NightscoutSyncService(NightScoutIntegration nightScoutIntegration,
                                 CgmReadingService cgmReadingService,
                                 UserGlucoseSyncStateService syncStateService,
                                 @Value("${app.glucose-sync.entry-count:100}") int entryCount,
                                 @Value("${app.glucose-sync.backfill-page-size:1000}") int backfillPageSize,
                                 @Value("${app.glucose-sync.backfill-max-pages:30}") int backfillMaxPages,
                                 @Value("${app.glucose-sync.backfill-max-age:P14D}") Duration backfillMaxAge) {
        this(nightScoutIntegration, cgmReadingService, syncStateService, entryCount,
                backfillPageSize, backfillMaxPages, backfillMaxAge, Clock.systemUTC());
    }

    NightscoutSyncService(NightScoutIntegration nightScoutIntegration,
                          CgmReadingService cgmReadingService,
                          UserGlucoseSyncStateService syncStateService,
                          int entryCount,
                          int backfillPageSize,
                          int backfillMaxPages,
                          Duration backfillMaxAge,
                          Clock clock) {
        this.nightScoutIntegration = nightScoutIntegration;
        this.cgmReadingService = cgmReadingService;
        this.syncStateService = syncStateService;
        this.entryCount = entryCount;
        this.backfillPageSize = backfillPageSize;
        this.backfillMaxPages = backfillMaxPages;
        this.backfillMaxAge = backfillMaxAge;
        this.clock = clock;
    }

    public SyncResult syncUser(UUID userId) {
        try {
            UserGlucoseSyncState state = syncStateService.getOrCreate(userId);

            List<NightscoutEntryDto> entries = nightScoutIntegration.getGlucoseEntries(userId, entryCount);
            cgmReadingService.storeChartData(userId, entries, CgmReading.DataSource.NIGHTSCOUT);

            // A failed refill throws into the ERROR branch below, which leaves last_seen where it
            // was, so the next sync finds the same hole and tries again.
            backfillGap(userId, state.getLastSeenEntryTimestamp(), entries);

            OptionalLong newestTs = dates(entries).max();

            long previousSeen = state.getLastSeenEntryTimestamp() == null
                    ? Long.MIN_VALUE : state.getLastSeenEntryTimestamp();
            if (newestTs.isPresent() && newestTs.getAsLong() > previousSeen) {
                log.info("Glucose sync user={} new data (entries={}, newestTs={})",
                        userId, entries.size(), newestTs.getAsLong());
                return SyncResult.newData(newestTs.getAsLong());
            }
            log.info("Glucose sync user={} no new data (entries={})", userId, entries.size());
            return SyncResult.of(SyncOutcome.NO_CHANGE);
        } catch (Exception e) {
            log.warn("Glucose sync failed for user {}: {}", userId, e.getMessage());
            return SyncResult.of(SyncOutcome.ERROR);
        }
    }

    /**
     * Reads the entries between {@code lastSeen} and the oldest entry of the regular window when the
     * window is full and does not reach back to {@code lastSeen}. Pages go from newest to oldest, each
     * one ending just before the oldest entry of the page before.
     */
    private void backfillGap(UUID userId, Long lastSeen, List<NightscoutEntryDto> window) {
        if (lastSeen == null || window.size() < entryCount) {
            // First sync (nothing to join up to), or the window already holds all there is.
            return;
        }
        OptionalLong oldestInWindow = dates(window).min();
        if (oldestInWindow.isEmpty() || oldestInWindow.getAsLong() <= lastSeen) {
            return;
        }
        long after = Math.max(lastSeen, clock.millis() - backfillMaxAge.toMillis());
        long before = oldestInWindow.getAsLong();
        if (before <= after) {
            return;
        }
        log.info("Glucose sync user={} refilling gap {}..{} (last seen {})", userId, after, before, lastSeen);

        int inserted = 0;
        int pages = 0;
        boolean reachedEnd = false;
        while (pages < backfillMaxPages) {
            List<NightscoutEntryDto> page =
                    nightScoutIntegration.getGlucoseEntriesBetween(userId, after, before, backfillPageSize);
            pages++;
            if (page == null || page.isEmpty()) {
                reachedEnd = true;
                break;
            }
            inserted += cgmReadingService.storeChartData(userId, page, CgmReading.DataSource.NIGHTSCOUT);
            OptionalLong oldest = dates(page).min();
            if (page.size() < backfillPageSize || oldest.isEmpty() || oldest.getAsLong() >= before) {
                reachedEnd = true;
                break;
            }
            before = oldest.getAsLong();
        }
        if (!reachedEnd) {
            log.warn("Glucose sync user={} gap refill stopped after {} pages; entries before {} stay missing",
                    userId, pages, before);
        }
        log.info("Glucose sync user={} gap refill done: pages={}, inserted={}", userId, pages, inserted);
    }

    private static LongStream dates(List<NightscoutEntryDto> entries) {
        return entries.stream()
                .map(NightscoutEntryDto::getDate)
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue);
    }
}
