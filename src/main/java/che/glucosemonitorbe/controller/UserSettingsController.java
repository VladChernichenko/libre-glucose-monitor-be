package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@Tag(name = "COB Settings", description = "Carbs-on-board decay configuration per user")
@RestController
@RequestMapping("/api/user-settings")
@RequiredArgsConstructor
public class UserSettingsController {

    // No try/catch here: GlobalExceptionHandler answers every failure with its status and a logged
    // correlation id (503 for the database, 400 for bad input). These settings (ISF, carb ratios)
    // feed the dose, so a database failure must not look like a bad request.

    private final UserSettingsService userSettingsService;
    private final UserService userService;
    
    @Operation(summary = "Get COB settings for the authenticated user")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "Settings returned"),
                    @ApiResponse(responseCode = "401", description = "Unauthorized") })
    @GetMapping
    public ResponseEntity<UserSettingsDTO> getUserSettings(Authentication authentication) {
        UUID userId = getUserIdFromAuthentication(authentication);
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        return ResponseEntity.ok(settings);
    }
    
    @Operation(summary = "Create or update COB settings")
    @ApiResponse(responseCode = "200", description = "Settings saved")
    @PostMapping
    public ResponseEntity<UserSettingsDTO> saveUserSettings(
            Authentication authentication,
            @Valid @RequestBody UserSettingsDTO settingsDTO) {
        UUID userId = getUserIdFromAuthentication(authentication);
        UserSettingsDTO savedSettings = userSettingsService.saveUserSettings(userId, settingsDTO);
        return ResponseEntity.ok(savedSettings);
    }
    
    /**
     * Update COB settings for the authenticated user
     * @param authentication the authentication object
     * @param settingsDTO the settings to update
     * @return the updated COB settings DTO
     */
    @PutMapping
    public ResponseEntity<UserSettingsDTO> updateUserSettings(
            Authentication authentication,
            @Valid @RequestBody UserSettingsDTO settingsDTO) {
        UUID userId = getUserIdFromAuthentication(authentication);
        UserSettingsDTO updatedSettings = userSettingsService.saveUserSettings(userId, settingsDTO);
        return ResponseEntity.ok(updatedSettings);
    }
    
    /**
     * Delete COB settings for the authenticated user
     * @param authentication the authentication object
     * @return success response
     */
    @DeleteMapping
    public ResponseEntity<Void> deleteUserSettings(Authentication authentication) {
        UUID userId = getUserIdFromAuthentication(authentication);
        userSettingsService.deleteUserSettings(userId);
        return ResponseEntity.ok().build();
    }
    
    /**
     * Extract user ID from authentication object
     * @param authentication the authentication object
     * @return the user ID
     */
    private UUID getUserIdFromAuthentication(Authentication authentication) {
        if (authentication != null && authentication.getName() != null) {
            String username = authentication.getName();
            return userService.getUserByUsername(username).getId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
    }
}
