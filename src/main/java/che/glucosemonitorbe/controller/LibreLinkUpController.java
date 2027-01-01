package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.exception.InvalidConfigurationException;
import che.glucosemonitorbe.service.LibreLinkUpService;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.libre.LibreCredentialsRejectedException;
import che.glucosemonitorbe.service.libre.LibreRateLimitedException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Tag(name = "LibreLinkUp CGM", description = "FreeStyle Libre CGM integration - authentication, connections, and glucose readings")
@RestController
@RequestMapping("/api/libre")
// Wildcard CORS removed (BE-M6): defer to the restricted global CorsConfig like every other controller.
@RequiredArgsConstructor
public class LibreLinkUpController {

    private static final Logger logger = LoggerFactory.getLogger(LibreLinkUpController.class);

    private final LibreLinkUpService libreLinkUpService;
    private final LibreLinkUpSyncService libreLinkUpSyncService;
    private final UserService userService;
    private final UserDataSourceConfigService dataSourceConfigService;
    private final che.glucosemonitorbe.assistant.common.CgmFreshnessService cgmFreshness;
    private final che.glucosemonitorbe.sync.LibreSyncLane libreSyncLane;

    /** Resolve the UUID for the currently authenticated user. */
    private UUID userId(Authentication authentication) {
        return userService.getUserByUsername(authentication.getName()).getId();
    }

    @Operation(summary = "Authenticate with LibreLinkUp API")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "Auth token returned"),
                    @ApiResponse(responseCode = "400", description = "LibreLinkUp rejected the email or password"),
                    @ApiResponse(responseCode = "429", description = "LibreLinkUp rate-limited the request"),
                    @ApiResponse(responseCode = "502", description = "LibreLinkUp unreachable or failed") })
    @PostMapping("/auth/login")
    public ResponseEntity<?> authenticate(@RequestBody LibreAuthRequest authRequest, Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting LibreLinkUp authentication", username);

            LibreAuthResponse response = libreLinkUpService.authenticate(authRequest, uid);
            logger.info("LibreLinkUp authentication successful for user {}", username);

            // Persist LLU credentials so the background scheduler can re-authenticate.
            try {
                dataSourceConfigService.upsertLibreConfig(
                        uid,
                        authRequest.getEmail(),
                        authRequest.getPassword(),
                        authRequest.getLocale(),
                        null  // patientId resolved separately via /connections
                );
            } catch (Exception ex) {
                logger.warn("Failed to persist LibreLinkUp config for user {}: {}", username, ex.getMessage());
            }

            return ResponseEntity.ok(response);
        } catch (Exception e) {
            logger.error("LibreLinkUp authentication failed for user {}: {}", authentication.getName(), e.getMessage());
            throw libreFailure("Could not sign in to LibreLinkUp", e);
        }
    }

    /**
     * Get LibreLinkUp connections; also persists resolved patientId to the stored LLU config.
     */
    @GetMapping("/connections")
    public ResponseEntity<?> getConnections(Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting LibreLinkUp connections", username);

            List<LibreConnection> connections = libreLinkUpService.getConnections(uid);

            // Persist patientId from first connection so the scheduler can poll glucose data.
            if (!connections.isEmpty()) {
                String patientId = connections.get(0).getPatientId();
                if (patientId != null && !patientId.isBlank()) {
                    try {
                        dataSourceConfigService.upsertLibreConfig(uid, null, null, null, patientId);
                    } catch (Exception ex) {
                        logger.warn("Failed to update patientId in LibreLinkUp config for user {}: {}", username, ex.getMessage());
                    }
                }
            }
            logger.info("Retrieved {} LibreLinkUp connections for user {}", connections.size(), username);

            return ResponseEntity.ok(connections);
        } catch (Exception e) {
            logger.error("Failed to fetch LibreLinkUp connections for user {}: {}", authentication.getName(), e.getMessage());
            throw libreFailure("Could not fetch LibreLinkUp connections", e);
        }
    }

    @Operation(summary = "Get CGM glucose graph data for a patient")
    @ApiResponse(responseCode = "200", description = "Glucose readings returned")
    @GetMapping("/connections/{patientId}/graph")
    public ResponseEntity<?> getGlucoseData(
            @PathVariable String patientId,
            @RequestParam(defaultValue = "1") int days,
            Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting LibreLinkUp glucose data for patient {}", username, patientId);

            LibreGlucoseData glucoseData = libreLinkUpService.getGlucoseData(patientId, days, uid);
            logger.info("Retrieved {} glucose readings for patient {} and user {}", 
                       glucoseData.getData().size(), patientId, username);

            return ResponseEntity.ok(glucoseData);
        } catch (Exception e) {
            logger.error("Failed to fetch LibreLinkUp glucose data for patient {} and user {}: {}", 
                        patientId, authentication.getName(), e.getMessage());
            throw libreFailure("Could not fetch glucose data from LibreLinkUp", e);
        }
    }

    /**
     * On-demand LibreLinkUp sync for the authenticated user. Fetches the latest CGM readings
     * immediately and stores them in the chart cache, bypassing the periodic scheduler interval so
     * the iOS refresh button does not have to wait for the next tick.
     *
     * <p>Concurrency-safe via {@link LibreLinkUpSyncService}: per-user locking serialises a user's
     * syncs (manual + scheduled), different users run in parallel, and rapid repeat taps are
     * coalesced.
     */
    @Operation(summary = "Refresh LibreLinkUp readings now (on-demand sync)")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Sync completed (new or unchanged data)"),
            @ApiResponse(responseCode = "202", description = "A sync for this user is already in progress"),
            @ApiResponse(responseCode = "409", description = "No LibreLinkUp credentials configured"),
            @ApiResponse(responseCode = "429", description = "LibreLinkUp rate-limited the request"),
            @ApiResponse(responseCode = "502", description = "Sync failed (auth/network error)")
    })
    @PostMapping("/sync-now")
    public ResponseEntity<?> syncNow(Authentication authentication) {
        UUID uid = userId(authentication);
        logger.info("User {} requested on-demand LibreLinkUp sync", authentication.getName());

        che.glucosemonitorbe.sync.SyncResult result = libreLinkUpSyncService.syncUser(uid, true);
        try {
            libreSyncLane.onForcedSync(uid, result);
        } catch (RuntimeException e) {
            logger.warn("Lane bookkeeping after on-demand sync failed for user {}: {}", uid, e.toString());
        }
        che.glucosemonitorbe.sync.SyncOutcome outcome = result.outcome();
        logger.info("On-demand LibreLinkUp sync for user {} -> {}", authentication.getName(), outcome);

        HttpStatus status = switch (outcome) {
            case NEW_DATA, NO_CHANGE                  -> HttpStatus.OK;
            case IN_PROGRESS                          -> HttpStatus.ACCEPTED;
            case SKIPPED_NO_CREDS                     -> HttpStatus.CONFLICT;
            case ERROR                                -> HttpStatus.BAD_GATEWAY;
            case UNAVAILABLE                          -> HttpStatus.SERVICE_UNAVAILABLE;
            case RATE_LIMITED                         -> HttpStatus.TOO_MANY_REQUESTS;
        };
        return ResponseEntity.status(status).body(java.util.Map.of("outcome", outcome.name()));
    }

    /**
     * Whether LibreLinkUp is answering for the authenticated user (the upstream circuit breaker).
     * Cheap: reads in-memory state only, never calls LibreLinkUp, so the app can poll it on every refresh.
     */
    @Operation(summary = "LibreLinkUp availability for the current user (circuit breaker state)")
    @ApiResponse(responseCode = "200", description = "Upstream status returned")
    @GetMapping("/status")
    public ResponseEntity<LibreUpstreamStatusDTO> upstreamStatus(Authentication authentication) {
        java.util.UUID userId = userId(authentication);
        // LibreLinkUp can answer normally and still have nothing new (sensor or phone app not
        // uploading): report the newest reading's age too, or that outage never reaches the app.
        java.util.Optional<Long> newest = cgmFreshness.newestReadingAt(userId);
        return ResponseEntity.ok(libreLinkUpSyncService.upstreamStatus(userId).withNewestReading(
                newest.orElse(null),
                che.glucosemonitorbe.assistant.common.CgmFreshnessService.isStale(newest, java.time.Instant.now())));
    }

    /**
     * Get real-time glucose reading for a specific patient
     */
    @GetMapping("/connections/{patientId}/current")
    public ResponseEntity<?> getCurrentGlucose(
            @PathVariable String patientId,
            Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting current LibreLinkUp glucose for patient {}", username, patientId);

            LibreGlucoseReading currentReading = libreLinkUpService.getCurrentGlucose(patientId, uid);
            logger.info("Retrieved current glucose reading for patient {} and user {}", patientId, username);

            return ResponseEntity.ok(currentReading);
        } catch (Exception e) {
            logger.error("Failed to fetch current LibreLinkUp glucose for patient {} and user {}: {}", 
                        patientId, authentication.getName(), e.getMessage());
            throw libreFailure("Could not fetch the current glucose from LibreLinkUp", e);
        }
    }

    /**
     * Get historical glucose data for a specific patient
     */
    @GetMapping("/connections/{patientId}/history")
    public ResponseEntity<?> getGlucoseHistory(
            @PathVariable String patientId,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting LibreLinkUp glucose history for patient {} ({} days)", username, patientId, days);

            LibreGlucoseData historyData = libreLinkUpService.getGlucoseHistory(patientId, days, startDate, endDate, uid);
            logger.info("Retrieved {} historical glucose readings for patient {} and user {}", 
                       historyData.getData().size(), patientId, username);

            return ResponseEntity.ok(historyData);
        } catch (Exception e) {
            logger.error("Failed to fetch LibreLinkUp glucose history for patient {} and user {}: {}", 
                        patientId, authentication.getName(), e.getMessage());
            throw libreFailure("Could not fetch glucose history from LibreLinkUp", e);
        }
    }

    /**
     * Get active sensor information (model, serial number, activation date, days remaining).
     * Data is extracted from the activeSensors node of the LibreLinkUp /graph response.
     */
    @Operation(summary = "Get active sensor information for a patient")
    @ApiResponse(responseCode = "200", description = "Sensor info returned")
    @GetMapping("/connections/{patientId}/sensor")
    public ResponseEntity<?> getSensorInfo(
            @PathVariable String patientId,
            Authentication authentication) {
        UUID uid = userId(authentication);
        try {
            String username = authentication.getName();
            logger.info("User {} requesting sensor info for patient {}", username, patientId);

            LibreSensorInfo info = libreLinkUpService.getSensorInfo(patientId, uid);
            logger.info("Retrieved sensor info for patient {} and user {}: {}", patientId, username, info);

            return ResponseEntity.ok(info);
        } catch (Exception e) {
            logger.error("Failed to fetch sensor info for patient {} and user {}: {}",
                    patientId, authentication.getName(), e.getMessage());
            throw libreFailure("Could not fetch sensor info from LibreLinkUp", e);
        }
    }

    /**
     * Maps a LibreLinkUp failure (already logged by the caller) to the standard JSON error body.
     * Only what the user can act on is 4xx: rejected credentials or a missing LibreLinkUp login
     * (400) and LibreLinkUp rate-limiting (429). Anything else is LibreLinkUp failing or
     * unreachable (502). The upstream error text is never returned, only a fixed message.
     */
    static ResponseStatusException libreFailure(String what, Exception e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof LibreCredentialsRejectedException) {
                return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        what + ": LibreLinkUp rejected the email or password. Check them and sign in again.", e);
            }
            if (t instanceof InvalidConfigurationException) {
                return new ResponseStatusException(HttpStatus.BAD_REQUEST, what + ": " + t.getMessage(), e);
            }
            if (t instanceof LibreRateLimitedException) {
                return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        what + ": LibreLinkUp is limiting requests. Wait a few minutes and try again.", e);
            }
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                what + ": LibreLinkUp did not respond as expected. Please try again later.", e);
    }
}
