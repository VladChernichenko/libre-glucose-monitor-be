package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

@Tag(name = "Auth", description = "Authentication - login, register, logout, token refresh")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    /** Set when the server is reachable from the internet and no new accounts are wanted. */
    @Value("${security.registration.closed:false}")
    private boolean registrationClosed;

    @Operation(summary = "Login with username and password")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "JWT tokens returned"),
                    @ApiResponse(responseCode = "401", description = "Invalid credentials") })
    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody AuthRequest request) {
        AuthResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    /**
     * Name of the local test account the app's "Test login" button signs in as. Empty (the default) turns the
     * endpoint off; set {@code APP_TEST_LOGIN_USERNAME} only on a machine that holds synthetic data.
     */
    @Value("${security.test-login.username:${APP_TEST_LOGIN_USERNAME:}}")
    private String testLoginUsername;

    @Operation(summary = "Sign in as the configured test account (404 unless it is enabled)")
    @PostMapping("/test-login")
    public ResponseEntity<AuthResponse> testLogin() {
        if (!StringUtils.hasText(testLoginUsername)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok(authService.loginAsExistingUser(testLoginUsername));
    }

    @Operation(summary = "Register a new user")
    @ApiResponses({ @ApiResponse(responseCode = "201", description = "User registered, JWT tokens returned"),
                    @ApiResponse(responseCode = "400", description = "Username already taken") })
    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        if (registrationClosed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Registration is closed");
        }
        AuthResponse response = authService.register(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @Operation(summary = "Refresh access token using refresh token")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "New access token issued"),
                    @ApiResponse(responseCode = "401", description = "Refresh token invalid or expired") })
    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refreshToken(@Valid @RequestBody RefreshTokenRequest request) {
        AuthResponse response = authService.refreshToken(request);
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Logout and blacklist the provided access token")
    @ApiResponse(responseCode = "200", description = "Token blacklisted")
    @PostMapping("/logout")
    public ResponseEntity<LogoutResponse> logout(@Valid @RequestBody LogoutRequest request) {
        LogoutResponse response = authService.logout(request);
        if (!response.isSuccess()) {
            return ResponseEntity.badRequest().body(response);
        }
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Logout from all devices for the authenticated user")
    @PostMapping("/logout-all")
    public ResponseEntity<LogoutResponse> logoutAllDevices() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(LogoutResponse.error("Authentication required"));
        }
        LogoutResponse response = authService.logoutAllDevices(authentication.getName());
        if (!response.isSuccess()) {
            return ResponseEntity.badRequest().body(response);
        }
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Issue a separate session for another device of the signed-in user (Apple Watch)")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "New, independent JWT pair returned"),
                    @ApiResponse(responseCode = "401", description = "Caller is not signed in") })
    @PostMapping("/device-session")
    public ResponseEntity<AuthResponse> deviceSession() {
        // /api/auth/** is permitAll, so an unauthenticated caller arrives here as anonymous: reject it here.
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken
                || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(authService.issueDeviceSession(authentication.getName()));
    }

    @GetMapping("/test")
    public ResponseEntity<String> test() {
        return ResponseEntity.ok("Auth endpoint is working!");
    }

    /**
     * Helper endpoint to extract token from Authorization header for logout
     */
    @PostMapping("/logout-current")
    public ResponseEntity<LogoutResponse> logoutCurrent(HttpServletRequest request) {
        String token = getJwtFromRequest(request);
        if (!StringUtils.hasText(token)) {
            return ResponseEntity.ok(LogoutResponse.error("No token found in request"));
        }

        LogoutRequest logoutRequest = new LogoutRequest();
        logoutRequest.setAccessToken(token);

        LogoutResponse response = authService.logout(logoutRequest);
        if (!response.isSuccess()) {
            return ResponseEntity.badRequest().body(response);
        }
        return ResponseEntity.ok(response);
    }

    private String getJwtFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}
