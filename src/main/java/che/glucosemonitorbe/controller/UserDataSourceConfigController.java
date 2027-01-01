package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.domain.UserDataSourceConfig;
import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Tag(name = "Data Source Config", description = "CGM data source configuration - Nightscout and LibreLinkUp credentials")
@Slf4j
@RestController
@RequestMapping("/api/user/data-source-config")
@RequiredArgsConstructor
public class UserDataSourceConfigController {

    private final UserDataSourceConfigService configService;
    private final UserService userService;

    @Operation(summary = "Save or update a CGM data source configuration")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "Configuration saved"),
                    @ApiResponse(responseCode = "400", description = "Invalid configuration"),
                    @ApiResponse(responseCode = "401", description = "Unauthorized") })
    @PostMapping
    public ResponseEntity<UserDataSourceConfigDto> saveConfig(
            @Valid @RequestBody DataSourceConfigRequestDto request,
            Authentication authentication) {
        
        try {
            log.info("User {} saving data source configuration: {}", authentication.getName(), request.getDataSource());
            
            UUID userId = userService.getUserByUsername(authentication.getName()).getId();
            UserDataSourceConfigDto savedConfig = configService.saveConfig(userId, request);
            
            log.info("Successfully saved data source configuration for user {}", authentication.getName());
            return ResponseEntity.ok(savedConfig);
            
        } catch (IllegalArgumentException e) {
            log.error("Invalid configuration request from user {}: {}", authentication.getName(), e.getMessage());
            throw badRequest(e);
        } catch (Exception e) {
            log.error("Error saving configuration for user {}: {}", authentication.getName(), e.getMessage(), e);
            throw internalError("Could not save the data source configuration. Please try again.", e);
        }
    }

    /**
     * Get all configurations for the authenticated user
     */
    @GetMapping
    public ResponseEntity<List<UserDataSourceConfigDto>> getAllConfigs(Authentication authentication) {
        try {
            log.info("User {} requesting all data source configurations", authentication.getName());
            
            UUID userId = userService.getUserByUsername(authentication.getName()).getId();
            List<UserDataSourceConfigDto> configs = configService.getAllConfigs(userId);
            
            log.info("Retrieved {} configurations for user {}", configs.size(), authentication.getName());
            return ResponseEntity.ok(configs);
            
        } catch (Exception e) {
            log.error("Error retrieving configurations for user {}: {}", authentication.getName(), e.getMessage(), e);
            throw internalError("Could not load the data source configurations. Please try again.", e);
        }
    }

    /**
     * Get active configuration for a specific data source type
     */
    @GetMapping("/active/{dataSource}")
    public ResponseEntity<UserDataSourceConfigDto> getActiveConfig(
            @PathVariable UserDataSourceConfig.DataSourceType dataSource,
            Authentication authentication) {
        
        try {
            log.info("User {} requesting active {} configuration", authentication.getName(), dataSource);
            
            UUID userId = userService.getUserByUsername(authentication.getName()).getId();
            return configService.getActiveConfig(userId, dataSource)
                    .map(config -> {
                        log.info("Found active {} configuration for user {}", dataSource, authentication.getName());
                        return ResponseEntity.ok(config);
                    })
                    .orElseGet(() -> {
                        log.info("No active {} configuration found for user {}", dataSource, authentication.getName());
                        return ResponseEntity.notFound().build();
                    });
            
        } catch (Exception e) {
            log.error("Error retrieving active {} configuration for user {}: {}", dataSource, authentication.getName(), e.getMessage(), e);
            throw internalError("Could not load the active data source configuration. Please try again.", e);
        }
    }

    /**
     * Delete a configuration
     */
    @DeleteMapping("/{configId}")
    public ResponseEntity<String> deleteConfig(
            @PathVariable UUID configId,
            Authentication authentication) {
        
        try {
            log.info("User {} deleting configuration {}", authentication.getName(), configId);
            
            UUID userId = userService.getUserByUsername(authentication.getName()).getId();
            configService.deleteConfig(userId, configId);
            
            log.info("Successfully deleted configuration {} for user {}", configId, authentication.getName());
            return ResponseEntity.ok("Configuration deleted successfully");
            
        } catch (IllegalArgumentException e) {
            log.error("Invalid deletion request from user {}: {}", authentication.getName(), e.getMessage());
            throw badRequest(e);
        } catch (Exception e) {
            log.error("Error deleting configuration {} for user {}: {}", configId, authentication.getName(), e.getMessage(), e);
            throw internalError("Could not delete the data source configuration. Please try again.", e);
        }
    }

    /** Client-actionable rejection from the service: 400 with its reason in the standard JSON error body. */
    private static ResponseStatusException badRequest(IllegalArgumentException e) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }

    /** Unexpected failure (already logged): 500 with a safe message, never the exception text. */
    private static ResponseStatusException internalError(String message, Exception e) {
        return new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, message, e);
    }
}
