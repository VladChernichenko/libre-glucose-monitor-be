package che.glucosemonitorbe.scheduler;

import che.glucosemonitorbe.repository.UserDataSourceConfigRepository;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import che.glucosemonitorbe.sync.SyncResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps inactive LibreLinkUp users' readings from being lost. LibreLinkUp's graph only reaches back
 * about 12 h, and the Libre lane stops polling a user once they are marked inactive, so a user who
 * stays away longer than that comes back to a hole that can never be refilled. This job syncs each
 * inactive credentialed Libre user once per {@code idle-keepalive-interval} (default 6 h, well
 * inside the 12 h graph), which stores the readings and nothing else: it writes no sync state, so
 * the lane picks the user up as before when they return.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.glucose-sync.enabled", havingValue = "true", matchIfMissing = true)
public class IdleLibreKeepAliveScheduler {

    private final UserDataSourceConfigRepository configRepository;
    private final LibreLinkUpSyncService syncService;
    private final Duration interval;
    private final Clock clock;

    /** Last keep-alive attempt per user. In memory: a restart costs at most one extra sync each. */
    private final Map<UUID, Instant> lastAttempt = new ConcurrentHashMap<>();

    @Autowired
    public IdleLibreKeepAliveScheduler(UserDataSourceConfigRepository configRepository,
                                       LibreLinkUpSyncService syncService,
                                       @Value("${app.glucose-sync.idle-keepalive-interval:PT6H}") Duration interval) {
        this(configRepository, syncService, interval, Clock.systemUTC());
    }

    IdleLibreKeepAliveScheduler(UserDataSourceConfigRepository configRepository,
                                LibreLinkUpSyncService syncService,
                                Duration interval,
                                Clock clock) {
        this.configRepository = configRepository;
        this.syncService = syncService;
        this.interval = interval;
        this.clock = clock;
    }

    @Scheduled(
            fixedDelayString = "${app.glucose-sync.idle-keepalive-check-ms:900000}",
            initialDelayString = "${app.glucose-sync.idle-keepalive-check-ms:900000}"
    )
    public void syncIdleUsers() {
        if (interval.isZero() || interval.isNegative()) {
            return;
        }
        List<UUID> idle;
        try {
            idle = configRepository.findInactiveLibreUserIdsWithCredentials();
        } catch (RuntimeException e) {
            log.warn("Idle Libre keep-alive: could not list inactive users: {}", e.toString());
            return;
        }
        lastAttempt.keySet().retainAll(new HashSet<>(idle));
        for (UUID userId : idle) {
            Instant now = clock.instant();
            Instant last = lastAttempt.get(userId);
            if (last != null && now.isBefore(last.plus(interval))) {
                continue;
            }
            lastAttempt.put(userId, now);
            try {
                SyncResult result = syncService.syncUser(userId, false);
                log.info("Idle Libre keep-alive user={} outcome={}", userId, result.outcome());
            } catch (RuntimeException e) {
                log.warn("Idle Libre keep-alive user={} failed: {}", userId, e.toString());
            }
        }
    }
}
