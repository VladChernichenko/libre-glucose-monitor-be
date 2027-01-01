package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.UserDataSourceConfig;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.NightscoutEntryDto;
import che.glucosemonitorbe.exception.ExternalServiceException;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.service.CgmReadingService;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Tag(name = "Nightscout CGM", description = "Nightscout CGM data retrieval, stored chart data, and background sync")
@Slf4j
@RestController
@RequestMapping("/api/nightscout")
@RequiredArgsConstructor
public class NightscoutController {
    
    private final NightScoutIntegration nightScoutIntegration;
    private final CgmReadingService chartDataService;
    private final UserService userService;
    private final UserDataSourceConfigService dataSourceConfigService;
    
    @Operation(summary = "Get recent glucose entries from Nightscout or stored cache")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "Glucose entries returned"),
                    @ApiResponse(responseCode = "401", description = "Unauthorized") })
    @GetMapping("/entries")
    public ResponseEntity<List<NightscoutEntryDto>> getGlucoseEntries(
            @RequestParam(value = "count", defaultValue = "100") int count,
            @RequestParam(value = "useStored", defaultValue = "false") boolean useStored,
            @RequestHeader(value = "X-Timezone-Offset", required = false) String timezoneOffset,
            @RequestHeader(value = "X-Timezone", required = false) String timezone,
            Authentication authentication) {
        
        UUID userId = userService.getUserByUsername(authentication.getName()).getId();

        if (useStored) {
            List<NightscoutEntryDto> storedEntries = chartDataService.getChartDataAsEntries(userId);
            if (storedEntries.size() > count) {
                int from = Math.max(0, storedEntries.size() - count);
                storedEntries = storedEntries.subList(from, storedEntries.size());
            }
            applyTimezoneOffsetToEntries(storedEntries, timezone, timezoneOffset);
            log.info("Returning {} stored chart entries for user {}", storedEntries.size(), authentication.getName());
            return ResponseEntity.ok(storedEntries);
        }

        try {
            // The cache in NightScoutIntegration returns a shared list - copy before mutating so
            // per-request timezone offsets don't corrupt the cached value for the next caller.
            List<NightscoutEntryDto> cached = nightScoutIntegration.getGlucoseEntries(userId, count);
            List<NightscoutEntryDto> entries = copyEntries(cached);
            log.info("Fetched {} entries from Nightscout", entries.size());

            applyTimezoneOffsetToEntries(entries, timezone, timezoneOffset);

            // Offload persistence to a dedicated pool so the HTTP response returns immediately.
            chartDataService.storeChartDataAsync(userId, entries, CgmReading.DataSource.NIGHTSCOUT);
            return ResponseEntity.ok(entries);
        } catch (Exception e) {
            log.error("Failed to fetch glucose entries", e);
            throw new ExternalServiceException("Failed to fetch glucose data: " + rootCauseMessage(e), e);
        }
    }

    private static List<NightscoutEntryDto> copyEntries(List<NightscoutEntryDto> source) {
        List<NightscoutEntryDto> out = new ArrayList<>(source.size());
        for (NightscoutEntryDto e : source) {
            out.add(new NightscoutEntryDto(
                    e.getId(), e.getSgv(), e.getDate(), e.getDateString(),
                    e.getTrend(), e.getDirection(), e.getDevice(), e.getType(),
                    e.getUtcOffset(), e.getSysTime()));
        }
        return out;
    }

    private static String rootCauseMessage(Throwable e) {
        Throwable c = e;
        String best = e.getMessage() != null ? e.getMessage() : "";
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
            if (c.getMessage() != null && !c.getMessage().isBlank()) {
                best = c.getMessage();
            }
        }
        return best.isBlank() ? "Unknown error" : best;
    }

    private void applyTimezoneOffsetToEntries(List<NightscoutEntryDto> entries, String timezone, String timezoneOffset) {
        if (entries.isEmpty()) {
            return;
        }
        entries.stream()
                .filter(e -> e.getUtcOffset() == null || e.getUtcOffset() == 0)
                .forEach(e -> {
                    Integer utcOffset = clientUtcOffsetMinutes(e.getDate(), timezone, timezoneOffset);
                    if (utcOffset != null) {
                        e.setUtcOffset(utcOffset);
                    }
                });
    }

    /**
     * The client's UTC offset, in minutes EAST of UTC (UTC+3 is 180), at the moment {@code epochMs}.
     *
     * <p>The {@code X-Timezone} IANA id wins when it parses: it gives the right offset for each entry,
     * also across a DST change. Otherwise {@code X-Timezone-Offset} is read in the JavaScript
     * convention ({@code Date.getTimezoneOffset()}, minutes BEHIND UTC, so UTC+3 is -180), which is
     * what the web client sends. The iOS app sends its offset the other way round, but it always sends
     * {@code X-Timezone} too, so the id covers it. Null when neither header is usable.
     */
    static Integer clientUtcOffsetMinutes(Long epochMs, String timezone, String timezoneOffset) {
        ZoneId zone = UserZones.parseIana(timezone);
        if (zone != null) {
            Instant at = epochMs == null ? Instant.now() : Instant.ofEpochMilli(epochMs);
            return zone.getRules().getOffset(at).getTotalSeconds() / 60;
        }
        if (timezoneOffset == null || timezoneOffset.isBlank()) {
            return null;
        }
        try {
            return -Integer.parseInt(timezoneOffset.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid timezone offset format: {}", timezoneOffset);
            return null;
        }
    }
    
    @GetMapping("/entries/current")
    public ResponseEntity<NightscoutEntryDto> getCurrentGlucose(
            @RequestHeader(value = "X-Timezone-Offset", required = false) String timezoneOffset,
            @RequestHeader(value = "X-Timezone", required = false) String timezone,
            Authentication authentication) {
        log.info("User {} requesting current glucose", authentication.getName());
        
        try {
            // Get user UUID
            UUID userId = userService.getUserByUsername(authentication.getName()).getId();
            NightscoutEntryDto currentGlucose = nightScoutIntegration.getCurrentGlucose(userId);
            log.info("Fetched current glucose from Nightscout");
            
            // Apply the client's offset if the entry doesn't have one
            if (currentGlucose != null && currentGlucose.getUtcOffset() == null) {
                Integer utcOffset = clientUtcOffsetMinutes(currentGlucose.getDate(), timezone, timezoneOffset);
                if (utcOffset != null) {
                    currentGlucose.setUtcOffset(utcOffset);
                }
            }
            
            return ResponseEntity.ok(currentGlucose);
        } catch (Exception e) {
            log.error("Failed to fetch current glucose", e);
            throw new ExternalServiceException("Failed to fetch current glucose: " + rootCauseMessage(e), e);
        }
    }
    
    @GetMapping("/entries/date-range")
    public ResponseEntity<List<NightscoutEntryDto>> getGlucoseEntriesByDate(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endDate,
            @RequestParam(value = "useStored", defaultValue = "false") boolean useStored,
            @RequestHeader(value = "X-Timezone-Offset", required = false) String timezoneOffset,
            @RequestHeader(value = "X-Timezone", required = false) String timezone,
            Authentication authentication) {
        
        log.info("User {} requesting glucose entries from {} to {} (useStored: {})", 
                authentication.getName(), startDate, endDate, useStored);
        
        // Get user UUID
        UUID userId = userService.getUserByUsername(authentication.getName()).getId();
        
        if (useStored) {
            List<NightscoutEntryDto> storedEntries = chartDataService.getChartDataAsEntries(userId);
            // BE-10 fix: filter by the requested date window; previously returned all stored entries.
            // NightscoutEntryDto.date is Unix epoch-ms (Long).
            long filterStartMs = startDate.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            long filterEndMs   = endDate.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            storedEntries = storedEntries.stream()
                    .filter(e -> e.getDate() != null
                            && e.getDate() >= filterStartMs
                            && e.getDate() <= filterEndMs)
                    .collect(java.util.stream.Collectors.toList());
            applyTimezoneOffsetToEntries(storedEntries, timezone, timezoneOffset);
            log.info("Returning {} stored entries (filtered {} to {}) for user {}",
                    storedEntries.size(), startDate, endDate, authentication.getName());
            return ResponseEntity.ok(storedEntries);
        }

        Instant startInstant = startDate.atZone(java.time.ZoneId.systemDefault()).toInstant();
        Instant endInstant = endDate.atZone(java.time.ZoneId.systemDefault()).toInstant();

        try {
            List<NightscoutEntryDto> entries = nightScoutIntegration.getGlucoseEntriesByDate(userId, startInstant, endInstant);
            log.info("Fetched {} entries from Nightscout", entries.size());

            applyTimezoneOffsetToEntries(entries, timezone, timezoneOffset);

            chartDataService.storeChartDataAsync(userId, entries, CgmReading.DataSource.NIGHTSCOUT);
            return ResponseEntity.ok(entries);
        } catch (Exception e) {
            log.error("Failed to fetch glucose entries by date", e);
            throw new ExternalServiceException("Failed to fetch glucose data: " + rootCauseMessage(e), e);
        }
    }
    
    @Operation(summary = "Get stored chart data for the authenticated user")
    @ApiResponse(responseCode = "200", description = "Stored chart data returned")
    @GetMapping("/chart-data")
    public ResponseEntity<List<NightscoutEntryDto>> getStoredChartData(
            @RequestParam(value = "count", defaultValue = "100") int count,
            @RequestParam(value = "since", required = false) Long sinceEpochMs,
            Authentication authentication) {

        UUID userId = userService.getUserByUsername(authentication.getName()).getId();

        List<NightscoutEntryDto> chartData = sinceEpochMs != null
                ? chartDataService.getChartDataAsEntriesSince(userId, sinceEpochMs)
                : chartDataService.getChartDataAsEntries(userId);

        // For LibreLinkUp users, only return entries written by the LLU scheduler
        // (id prefix "llu-"). This filters out any stale Nightscout data that may
        // remain in the table from a previous data-source configuration.
        boolean isLibreUser = dataSourceConfigService
                .getActiveConfigEntity(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP)
                .isPresent();
        if (isLibreUser) {
            chartData = chartData.stream()
                    .filter(e -> e.getId() != null && e.getId().startsWith("llu-"))
                    .collect(java.util.stream.Collectors.toList());
        }

        // When doing a full fetch (no since), cap to most recent `count` points
        if (sinceEpochMs == null && chartData.size() > count) {
            int from = Math.max(0, chartData.size() - count);
            chartData = chartData.subList(from, chartData.size());
        }

        log.info("Retrieved {} stored chart data entries for user {} (libreFiltered={}, since={})",
                chartData.size(), authentication.getName(), isLibreUser, sinceEpochMs);
        return ResponseEntity.ok(chartData);
    }
    
    @DeleteMapping("/chart-data")
    public ResponseEntity<String> clearStoredChartData(Authentication authentication) {
        log.info("User {} requesting to clear stored chart data", authentication.getName());
        
        // Get user UUID
        UUID userId = userService.getUserByUsername(authentication.getName()).getId();
        
        // Clear stored chart data
        chartDataService.clearChartData(userId);
        
        log.info("Cleared stored chart data for user {}", authentication.getName());
        return ResponseEntity.ok("Chart data cleared successfully");
    }
    
    @GetMapping("/health")
    public ResponseEntity<String> healthCheck(Authentication authentication) {
        log.info("User {} checking Nightscout proxy health", authentication.getName());
        return ResponseEntity.ok("Nightscout proxy is healthy");
    }
}
