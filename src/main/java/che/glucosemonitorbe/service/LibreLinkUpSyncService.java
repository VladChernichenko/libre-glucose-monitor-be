package che.glucosemonitorbe.service;

import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.circuitbreaker.CircuitBreaker;
import che.glucosemonitorbe.circuitbreaker.CircuitBreakerException;
import che.glucosemonitorbe.circuitbreaker.CircuitBreakerManager;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.UserDataSourceConfig;
import che.glucosemonitorbe.domain.UserGlucoseSyncState;
import che.glucosemonitorbe.dto.LibreGlucoseData;
import che.glucosemonitorbe.dto.LibreUpstreamStatusDTO;
import che.glucosemonitorbe.dto.NightscoutEntryDto;
import che.glucosemonitorbe.repository.UserDataSourceConfigRepository;
import che.glucosemonitorbe.service.libre.LibreLinkUpTrend;
import che.glucosemonitorbe.service.libre.LibreCredentialsRejectedException;
import che.glucosemonitorbe.service.libre.LibreRateLimitedException;
import che.glucosemonitorbe.sync.SyncOutcome;
import che.glucosemonitorbe.sync.SyncResult;
import org.springframework.web.client.HttpClientErrorException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fetches CGM readings from LibreLinkUp for a single user and stores them in the shared
 * {@code cgm_readings} cache (tagged with {@link CgmReading.DataSource#LIBRE_LINK_UP} so the
 * iOS chart endpoint works for both data sources).
 *
 * <p>Used by two callers:
 * <ul>
 *   <li>{@code LibreLinkUpGlucoseSyncScheduler} - periodic background sync ({@code force = false},
 *       next poll is decided by the caller).</li>
 *   <li>{@code LibreLinkUpController#syncNow} - on-demand sync triggered by the iOS refresh button
 *       ({@code force = true}, coalesced).</li>
 * </ul>
 *
 * <p><b>Concurrency.</b> Each user has a dedicated {@link ReentrantLock}, so:
 * <ul>
 *   <li>Different users sync fully in parallel (their LLU tokens and DB rows are independent).</li>
 *   <li>The same user never runs two syncs at once - a second request for that user either skips
 *       immediately (scheduler) or waits briefly (on-demand) for the in-flight sync.</li>
 *   <li>Rapid on-demand requests are coalesced: if a forced sync completed within
 *       {@code on-demand-min-interval-seconds}, the next forced request returns the just-synced
 *       data instead of hitting LibreLinkUp again.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LibreLinkUpSyncService {

    /** Consecutive failed LibreLinkUp fetches that open the upstream circuit. */
    static final int UPSTREAM_FAILURE_THRESHOLD = 3;
    /** How long an open upstream circuit rejects calls before allowing one reconnect attempt. */
    static final long UPSTREAM_OPEN_MS = 120_000;
    /** Trial calls allowed while HALF_OPEN; one success closes the circuit. */
    static final int UPSTREAM_HALF_OPEN_CALLS = 1;

    private final UserDataSourceConfigRepository configRepository;
    private final LibreLinkUpService libreLinkUpService;
    private final CgmReadingService cgmReadingService;
    private final UserGlucoseSyncStateService syncStateService;
    private final CircuitBreakerManager circuitBreakerManager;

    /** How long an on-demand request waits for an in-flight sync of the same user before giving up. */
    @Value("${app.libre-sync.on-demand-wait-seconds:25}")
    private long onDemandWaitSeconds;

    /** Minimum gap between two actual LLU fetches for the same user via on-demand sync. */
    @Value("${app.libre-sync.on-demand-min-interval-seconds:8}")
    private long onDemandMinIntervalSeconds;

    /** Per-user locks. Bounded by the number of distinct LibreLinkUp users (small). */
    private final ConcurrentHashMap<UUID, ReentrantLock> userLocks = new ConcurrentHashMap<>();

    /** Last completed forced (on-demand) sync per user, for request coalescing. */
    private final ConcurrentHashMap<UUID, Instant> lastForcedSyncAt = new ConcurrentHashMap<>();

    private ReentrantLock lockFor(UUID userId) {
        return userLocks.computeIfAbsent(userId, k -> new ReentrantLock());
    }

    /**
     * Per-user circuit around the whole LibreLinkUp fetch (login + graph). CLOSED: calls pass;
     * {@link #UPSTREAM_FAILURE_THRESHOLD} failures in a row -> OPEN: calls are rejected at once for
     * {@link #UPSTREAM_OPEN_MS}; then HALF_OPEN: the next sync (scheduler or on-demand) is the
     * reconnect attempt - success closes the circuit, failure re-opens it.
     */
    private CircuitBreaker upstreamBreaker(UUID userId) {
        return circuitBreakerManager.getCircuitBreaker("libre-upstream:" + userId,
                UPSTREAM_FAILURE_THRESHOLD, UPSTREAM_OPEN_MS, UPSTREAM_HALF_OPEN_CALLS);
    }

    /** Whether LibreLinkUp is answering for this user, read from the upstream circuit. */
    public LibreUpstreamStatusDTO upstreamStatus(UUID userId) {
        CircuitBreaker breaker = upstreamBreaker(userId);
        CircuitBreaker.State state = breaker.getState();
        boolean available = state == CircuitBreaker.State.CLOSED && breaker.getFailureCount() == 0;
        LocalDateTime retryAt = breaker.getRetryAt();
        Long retryIn = retryAt == null ? null
                : Math.max(0, Duration.between(LocalDateTime.now(), retryAt).getSeconds());
        boolean credentialsRejected = configRepository
                .findByUserIdAndDataSourceAndIsActiveTrue(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP)
                .map(c -> c.getLibreCredentialsRejectedAt() != null)
                .orElse(false);
        return new LibreUpstreamStatusDTO(available, state.name(), retryIn).withCredentialsRejected(credentialsRejected);
    }

    /**
     * Sync a single user's LibreLinkUp readings into chart storage.
     *
     * @param userId the user to sync
     * @param force  {@code true} for on-demand (wait for any in-flight sync of the
     *               same user); {@code false} for the scheduler (skip if busy)
     * @return the {@link SyncResult} of the attempt; this never writes {@code next_poll_at} (the caller does)
     */
    public SyncResult syncUser(UUID userId, boolean force) {
        ReentrantLock lock = lockFor(userId);
        boolean acquired;
        try {
            // Scheduler: tryLock(0) - skip instantly if this user is already syncing.
            // On-demand: wait up to onDemandWaitSeconds for the in-flight sync to finish.
            acquired = lock.tryLock(force ? onDemandWaitSeconds : 0, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("LibreLinkUp sync user={} interrupted while waiting for lock", userId);
            return SyncResult.of(SyncOutcome.ERROR);
        }
        if (!acquired) {
            log.debug("LibreLinkUp sync user={} skipped: another sync in progress (force={})", userId, force);
            return SyncResult.of(SyncOutcome.IN_PROGRESS);
        }
        try {
            // Coalesce rapid on-demand requests: if we just synced this user, the cache is already
            // fresh - don't hit LibreLinkUp again.
            if (force) {
                Instant last = lastForcedSyncAt.get(userId);
                if (last != null
                        && Duration.between(last, Instant.now()).getSeconds() < onDemandMinIntervalSeconds) {
                    log.debug("LibreLinkUp on-demand sync user={} coalesced (last forced sync {}s ago)",
                            userId, Duration.between(last, Instant.now()).getSeconds());
                    return SyncResult.of(SyncOutcome.NO_CHANGE);
                }
            }

            SyncResult outcome = doSync(userId, force);
            if (force) {
                lastForcedSyncAt.put(userId, Instant.now());
            }
            return outcome;
        } finally {
            lock.unlock();
        }
    }

    /** The actual fetch+store. Always called while holding this user's lock. */
    private SyncResult doSync(UUID userId, boolean force) {
        try {
            UserGlucoseSyncState state = syncStateService.getOrCreate(userId);

            UserDataSourceConfig cfg = configRepository
                    .findByUserIdAndDataSourceAndIsActiveTrue(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP)
                    .orElse(null);
            if (cfg == null || cfg.getLibreEmail() == null || cfg.getLibrePassword() == null
                    || cfg.getLibrePatientId() == null || cfg.getLibrePatientId().isBlank()) {
                log.warn("LibreLinkUp sync user={} skipped: missing credentials or patientId in config", userId);
                return SyncResult.of(SyncOutcome.SKIPPED_NO_CREDS);
            }
            if (cfg.getLibreCredentialsRejectedAt() != null) {
                log.info("LibreLinkUp sync user={} skipped: stored credentials were rejected at {}",
                        userId, cfg.getLibreCredentialsRejectedAt());
                return SyncResult.of(SyncOutcome.SKIPPED_NO_CREDS);
            }

            LibreGlucoseData glucoseData;
            try {
                glucoseData = upstreamBreaker(userId).execute(() -> fetchFromLibre(userId, cfg));
            } catch (CircuitBreakerException open) {
                log.info("LibreLinkUp sync user={} skipped: upstream circuit is open", userId);
                return SyncResult.unavailable(retryAtInstant(userId));
            }
            if (glucoseData == null || glucoseData.getData() == null || glucoseData.getData().isEmpty()) {
                log.info("LibreLinkUp sync user={} no readings returned", userId);
                return SyncResult.of(SyncOutcome.NO_CHANGE);
            }

            // /graph always returns the ~12 h window. Every point in it goes to storeChartData,
            // which skips the ones already stored, so a point that reaches LibreLinkUp after a
            // newer one (a sensor backlog uploaded once the phone is back in range) still fills
            // its hole. Only points newer than the last one seen count as new data.
            long prevSeen = state.getLastSeenEntryTimestamp() == null ? Long.MIN_VALUE
                    : state.getLastSeenEntryTimestamp();
            int graphCount = glucoseData.getData().size();

            List<NightscoutEntryDto> entries = new ArrayList<>();
            for (var reading : glucoseData.getData()) {
                if (reading.getTimestamp() == null) continue;
                long epochMs = reading.getTimestamp().getTime();
                // Convert mmol/L back to mg/dL for storage (NightscoutEntryDto uses mg/dL), by the
                // same factor the parser divided by, so the stored value is LibreLinkUp's own mg/dL.
                int sgv = (int) Math.round(GlucoseConversion.mmolToMgdl(reading.getValue()));
                String direction = LibreLinkUpTrend.toNightscoutDirection(
                        reading.getTrend() != null ? reading.getTrend() : 0);
                String id = "llu-" + cfg.getLibrePatientId().replace("-", "") + "-" + epochMs;
                NightscoutEntryDto entry = new NightscoutEntryDto(
                        id, sgv, epochMs,
                        Instant.ofEpochMilli(epochMs).toString(),
                        reading.getTrend(), direction,
                        "LibreLinkUp", "sgv", 0,
                        Instant.ofEpochMilli(epochMs).toString()
                );
                entries.add(entry);
            }

            if (entries.isEmpty()) {
                return SyncResult.of(SyncOutcome.NO_CHANGE);
            }

            int inserted = cgmReadingService.storeChartData(userId, entries, CgmReading.DataSource.LIBRE_LINK_UP);

            long newestTs = entries.stream().mapToLong(NightscoutEntryDto::getDate).max().orElseThrow();
            long newer = entries.stream().filter(e -> e.getDate() > prevSeen).count();
            log.info("LibreLinkUp sync user={} graph={}, inserted={}, after last recorded={}, refilled={} (lastSeen={})",
                    userId, graphCount, inserted, newer, Math.max(0, inserted - newer),
                    state.getLastSeenEntryTimestamp());
            if (newestTs <= prevSeen) {
                return SyncResult.of(SyncOutcome.NO_CHANGE);
            }
            log.info("LibreLinkUp sync user={} new data (readings={}, newestTs={}, force={})",
                    userId, newer, newestTs, force);
            return SyncResult.newData(newestTs);

        } catch (Exception e) {
            if (isCredentialsRejected(e)) {
                // Already flagged by LibreLinkUpService; the lane drops the user until new credentials.
                log.warn("LibreLinkUp sync user={} stopped: stored credentials rejected", userId);
                return SyncResult.of(SyncOutcome.SKIPPED_NO_CREDS);
            }
            // If the LLU API rejected the token (401 / "not authenticated"), evict it so the next
            // sync re-authenticates cleanly.
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("401") || msg.toLowerCase().contains("unauthorized")
                    || msg.toLowerCase().contains("not authenticated")) {
                libreLinkUpService.logout(userId);
                log.info("LibreLinkUp sync user={} - token rejected (401), evicted for re-auth", userId);
            }
            if (isRateLimited(e)) {
                log.warn("LibreLinkUp sync user={} rate limited (HTTP 429): {}", userId, e.getMessage());
                return SyncResult.of(SyncOutcome.RATE_LIMITED);
            }
            log.warn("LibreLinkUp sync failed for user {}: {}", userId, e.getMessage());
            return SyncResult.of(SyncOutcome.ERROR);
        }
    }

    private Instant retryAtInstant(UUID userId) {
        LocalDateTime retryAt = upstreamBreaker(userId).getRetryAt();
        return retryAt == null ? null : retryAt.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static boolean isCredentialsRejected(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof LibreCredentialsRejectedException) return true;
        }
        return false;
    }

    private static boolean isRateLimited(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof LibreRateLimitedException) return true;
            if (t instanceof HttpClientErrorException h && h.getStatusCode().value() == 429) return true;
        }
        return false;
    }

    /** The LibreLinkUp calls themselves: re-authenticate if needed, then fetch the graph. */
    private LibreGlucoseData fetchFromLibre(UUID userId, UserDataSourceConfig cfg) {
        try {
            libreLinkUpService.ensureSession(userId);
            return libreLinkUpService.getGlucoseData(cfg.getLibrePatientId(), 1, userId);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

}
