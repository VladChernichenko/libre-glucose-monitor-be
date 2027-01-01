package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.exception.GlobalExceptionHandler;
import che.glucosemonitorbe.exception.InvalidConfigurationException;
import che.glucosemonitorbe.service.libre.LibreCredentialsRejectedException;
import che.glucosemonitorbe.service.libre.LibreRateLimitedException;
import che.glucosemonitorbe.service.LibreLinkUpService;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Unit tests for LibreLinkUpController - covers all 9 endpoints (happy-path + error path).
 * Uses MockMvc standalone setup with mocked services; no Spring context overhead.
 */
@ExtendWith(MockitoExtension.class)
class LibreLinkUpControllerTest {

    @Mock LibreLinkUpService libreLinkUpService;
    @Mock UserService userService;
    @Mock UserDataSourceConfigService dataSourceConfigService;
    @Mock che.glucosemonitorbe.service.LibreLinkUpSyncService libreLinkUpSyncService;
    @Mock che.glucosemonitorbe.assistant.common.CgmFreshnessService cgmFreshness;
    @Mock che.glucosemonitorbe.sync.LibreSyncLane libreSyncLane;

    @InjectMocks LibreLinkUpController controller;

    private MockMvc mockMvc;
    private Authentication auth;
    private UUID userId;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        userId = UUID.randomUUID();
        UserDto userDto = UserDto.builder().id(userId).username("testuser").build();
        when(userService.getUserByUsername("testuser")).thenReturn(userDto);
        auth = new UsernamePasswordAuthenticationToken(
                "testuser", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    @DisplayName("POST /sync-now - RATE_LIMITED maps to 429")
    void syncNow_rateLimited_returns429() throws Exception {
        when(libreLinkUpSyncService.syncUser(userId, true))
                .thenReturn(che.glucosemonitorbe.sync.SyncResult.of(che.glucosemonitorbe.sync.SyncOutcome.RATE_LIMITED));

        mockMvc.perform(post("/api/libre/sync-now").principal(auth))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.outcome").value("RATE_LIMITED"));
    }

    @Test
    @DisplayName("POST /sync-now - notifies the Libre lane with the result")
    void syncNow_notifiesLane() throws Exception {
        che.glucosemonitorbe.sync.SyncResult result = che.glucosemonitorbe.sync.SyncResult.newData(42L);
        when(libreLinkUpSyncService.syncUser(userId, true)).thenReturn(result);

        mockMvc.perform(post("/api/libre/sync-now").principal(auth))
                .andExpect(status().isOk());

        verify(libreSyncLane).onForcedSync(userId, result);
    }

    @Test
    @DisplayName("POST /sync-now - lane bookkeeping failure still returns the sync outcome")
    void syncNow_laneBookkeepingFails_stillReturnsOutcomeStatus() throws Exception {
        che.glucosemonitorbe.sync.SyncResult result = che.glucosemonitorbe.sync.SyncResult.newData(42L);
        when(libreLinkUpSyncService.syncUser(userId, true)).thenReturn(result);
        doThrow(new RuntimeException("db down")).when(libreSyncLane).onForcedSync(userId, result);

        mockMvc.perform(post("/api/libre/sync-now").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("NEW_DATA"));
    }

    // -- GET /api/libre/status --------------------------------------------------

    @Test
    @DisplayName("GET /status - LibreLinkUp answering but no new reading for 55 min is reported stale")
    void status_reportsStaleReadingsWhileUpstreamIsUp() throws Exception {
        long readingAt = System.currentTimeMillis() - 55 * 60_000L;
        when(libreLinkUpSyncService.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(true, "CLOSED", null));
        when(cgmFreshness.newestReadingAt(userId)).thenReturn(java.util.Optional.of(readingAt));

        mockMvc.perform(get("/api/libre/status").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.lastReadingAt").value(readingAt))
                .andExpect(jsonPath("$.readingsStale").value(true));
    }

    @Test
    @DisplayName("GET /status - a reading 5 min old is not stale")
    void status_freshReadingIsNotStale() throws Exception {
        when(libreLinkUpSyncService.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(true, "CLOSED", null));
        when(cgmFreshness.newestReadingAt(userId))
                .thenReturn(java.util.Optional.of(System.currentTimeMillis() - 5 * 60_000L));

        mockMvc.perform(get("/api/libre/status").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.readingsStale").value(false));
    }

    @Test
    @DisplayName("GET /status - rejected Libre credentials are reported to the app")
    void status_reportsRejectedCredentials() throws Exception {
        when(libreLinkUpSyncService.upstreamStatus(userId)).thenReturn(
                new LibreUpstreamStatusDTO(true, "CLOSED", null).withCredentialsRejected(true));
        when(cgmFreshness.newestReadingAt(userId)).thenReturn(java.util.Optional.empty());

        mockMvc.perform(get("/api/libre/status").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credentialsRejected").value(true));
    }

    // -- POST /api/libre/auth/login --------------------------------------------

    @Test
    @DisplayName("POST /auth/login - success returns 200 with token")
    void authenticate_success_returns200() throws Exception {
        LibreAuthRequest req = new LibreAuthRequest("test@example.com", "secret");
        LibreAuthResponse resp = new LibreAuthResponse("tok-123", System.currentTimeMillis() + 86400_000L);
        when(libreLinkUpService.authenticate(any(), eq(userId))).thenReturn(resp);

        mockMvc.perform(post("/api/libre/auth/login")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("tok-123"));
    }

    @Test
    @DisplayName("POST /auth/login - upstream failure returns 502 JSON without the upstream text")
    void authenticate_upstreamFails_returns502Json() throws Exception {
        LibreAuthRequest req = new LibreAuthRequest("bad@example.com", "wrong");
        when(libreLinkUpService.authenticate(any(), any()))
                .thenThrow(new RuntimeException("LibreLinkUp authentication failed: HTTP 500 - internal detail"));

        mockMvc.perform(post("/api/libre/auth/login")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Could not sign in to LibreLinkUp")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("internal detail"))));
    }

    @Test
    @DisplayName("POST /auth/login - rejected email/password stays 400 with a JSON reason")
    void authenticate_credentialsRejected_returns400Json() throws Exception {
        LibreAuthRequest req = new LibreAuthRequest("bad@example.com", "wrong");
        when(libreLinkUpService.authenticate(any(), any()))
                .thenThrow(new LibreCredentialsRejectedException("LibreLinkUp authentication error: incorrect username/password"));

        mockMvc.perform(post("/api/libre/auth/login")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("rejected the email or password")));
    }

    @Test
    @DisplayName("POST /auth/login - LibreLinkUp rate limit returns 429 JSON")
    void authenticate_rateLimited_returns429Json() throws Exception {
        LibreAuthRequest req = new LibreAuthRequest("a@example.com", "pw");
        when(libreLinkUpService.authenticate(any(), any()))
                .thenThrow(new LibreRateLimitedException("LibreLinkUp authentication failed: HTTP 429", null));

        mockMvc.perform(post("/api/libre/auth/login")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Wait a few minutes")));
    }

    @Test
    @DisplayName("POST /auth/login - persists LLU config; DataSource exception is swallowed")
    void authenticate_dataSourceConfigFails_stillReturns200() throws Exception {
        LibreAuthRequest req = new LibreAuthRequest("test@example.com", "secret");
        LibreAuthResponse resp = new LibreAuthResponse("tok-ok", System.currentTimeMillis() + 86400_000L);
        when(libreLinkUpService.authenticate(any(), eq(userId))).thenReturn(resp);
        doThrow(new RuntimeException("DB error"))
                .when(dataSourceConfigService).upsertLibreConfig(any(), any(), any(), any(), any());

        mockMvc.perform(post("/api/libre/auth/login")
                        .principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("tok-ok"));
    }

    // -- GET /api/libre/connections --------------------------------------------

    @Test
    @DisplayName("GET /connections - returns list and persists patientId")
    void getConnections_success_returns200AndPersistsPatientId() throws Exception {
        LibreConnection conn = new LibreConnection("John Doe", "patient-1", "active", "2025-01-01T00:00:00Z");
        when(libreLinkUpService.getConnections(userId)).thenReturn(List.of(conn));

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].patientId").value("patient-1"));

        verify(dataSourceConfigService).upsertLibreConfig(eq(userId), isNull(), isNull(), isNull(), eq("patient-1"));
    }

    @Test
    @DisplayName("GET /connections - empty list skips patientId persist")
    void getConnections_empty_skipsPatientIdPersist() throws Exception {
        when(libreLinkUpService.getConnections(userId)).thenReturn(List.of());

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(dataSourceConfigService, never()).upsertLibreConfig(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("GET /connections - connection with null patientId skips persist")
    void getConnections_nullPatientId_skipsPatientIdPersist() throws Exception {
        LibreConnection conn = new LibreConnection("Jane", null, "active", "now");
        when(libreLinkUpService.getConnections(userId)).thenReturn(List.of(conn));

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isOk());

        verify(dataSourceConfigService, never()).upsertLibreConfig(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("GET /connections - patientId persist failure is swallowed")
    void getConnections_dataSourceConfigFails_stillReturns200() throws Exception {
        LibreConnection conn = new LibreConnection("John", "patient-2", "active", "now");
        when(libreLinkUpService.getConnections(userId)).thenReturn(List.of(conn));
        doThrow(new RuntimeException("DB error"))
                .when(dataSourceConfigService).upsertLibreConfig(any(), any(), any(), any(), any());

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET /connections - no LibreLinkUp login stored returns 400 JSON")
    void getConnections_notConnected_returns400Json() throws Exception {
        when(libreLinkUpService.getConnections(any())).thenThrow(new InvalidConfigurationException(
                "Not authenticated with LibreLinkUp. Sign in to LibreLinkUp in Settings."));

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Not authenticated with LibreLinkUp")));
    }

    @Test
    @DisplayName("GET /connections - rejected stored credentials wrapped in a fetch failure stay 400")
    void getConnections_wrappedCredentialsRejected_returns400Json() throws Exception {
        when(libreLinkUpService.getConnections(any())).thenThrow(new RuntimeException("Failed to fetch LibreLinkUp connections",
                new LibreCredentialsRejectedException("incorrect username/password")));

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("rejected the email or password")));
    }

    @Test
    @DisplayName("GET /connections - upstream error returns 502 JSON")
    void getConnections_serviceThrows_returns502Json() throws Exception {
        when(libreLinkUpService.getConnections(any())).thenThrow(new RuntimeException("Connection refused"));

        mockMvc.perform(get("/api/libre/connections").principal(auth))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("Could not fetch LibreLinkUp connections")));
    }

    // -- GET /api/libre/connections/{patientId}/graph --------------------------

    @Test
    @DisplayName("GET /connections/{id}/graph - returns 200 with glucose data")
    void getGlucoseData_success_returns200() throws Exception {
        LibreGlucoseData data = new LibreGlucoseData("p1", List.of(), "start", "end", "mmol/L");
        when(libreLinkUpService.getGlucoseData(eq("p1"), eq(1), eq(userId))).thenReturn(data);

        mockMvc.perform(get("/api/libre/connections/p1/graph").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value("p1"));
    }

    @Test
    @DisplayName("GET /connections/{id}/graph - upstream error returns 502 JSON")
    void getGlucoseData_serviceThrows_returns502Json() throws Exception {
        when(libreLinkUpService.getGlucoseData(any(), anyInt(), any()))
                .thenThrow(new RuntimeException("Network error"));

        mockMvc.perform(get("/api/libre/connections/p1/graph").principal(auth))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("LibreLinkUp")));
    }

    // -- GET /api/libre/connections/{patientId}/current ------------------------

    @Test
    @DisplayName("GET /connections/{id}/current - returns 200 with reading")
    void getCurrentGlucose_success_returns200() throws Exception {
        LibreGlucoseReading reading = new LibreGlucoseReading(
                new Date(), 7.5, 4, "->", "normal", "mmol/L", new Date());
        when(libreLinkUpService.getCurrentGlucose(eq("p1"), eq(userId))).thenReturn(reading);

        mockMvc.perform(get("/api/libre/connections/p1/current").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(7.5));
    }

    @Test
    @DisplayName("GET /connections/{id}/current - upstream error returns 502 JSON")
    void getCurrentGlucose_serviceThrows_returns502Json() throws Exception {
        when(libreLinkUpService.getCurrentGlucose(any(), any()))
                .thenThrow(new RuntimeException("No data"));

        mockMvc.perform(get("/api/libre/connections/p1/current").principal(auth))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("LibreLinkUp")));
    }

    // -- GET /api/libre/connections/{patientId}/history ------------------------

    @Test
    @DisplayName("GET /connections/{id}/history - returns 200 with default days")
    void getGlucoseHistory_success_returns200() throws Exception {
        LibreGlucoseData data = new LibreGlucoseData("p1", List.of(), null, null, "mmol/L");
        when(libreLinkUpService.getGlucoseHistory(eq("p1"), eq(7), isNull(), isNull(), eq(userId)))
                .thenReturn(data);

        mockMvc.perform(get("/api/libre/connections/p1/history").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value("p1"));
    }

    @Test
    @DisplayName("GET /connections/{id}/history - custom days and date range forwarded")
    void getGlucoseHistory_customParams_forwardedToService() throws Exception {
        LibreGlucoseData data = new LibreGlucoseData("p1", List.of(), "2025-01-01", "2025-01-14", "mmol/L");
        when(libreLinkUpService.getGlucoseHistory(eq("p1"), eq(14), eq("2025-01-01"), eq("2025-01-14"), eq(userId)))
                .thenReturn(data);

        mockMvc.perform(get("/api/libre/connections/p1/history")
                        .param("days", "14")
                        .param("startDate", "2025-01-01")
                        .param("endDate", "2025-01-14")
                        .principal(auth))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET /connections/{id}/history - upstream error returns 502 JSON")
    void getGlucoseHistory_serviceThrows_returns502Json() throws Exception {
        when(libreLinkUpService.getGlucoseHistory(any(), anyInt(), any(), any(), any()))
                .thenThrow(new RuntimeException("History error"));

        mockMvc.perform(get("/api/libre/connections/p1/history").principal(auth))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("LibreLinkUp")));
    }

    // -- GET /api/libre/connections/{patientId}/sensor -------------------------

    @Test
    @DisplayName("GET /connections/{id}/sensor - returns 200 with sensor info")
    void getSensorInfo_success_returns200() throws Exception {
        LibreSensorInfo info = new LibreSensorInfo(
                "FA-12345", "FreeStyle Libre 3", new Date(), new Date(), 5, 14, "active", 9);
        when(libreLinkUpService.getSensorInfo(eq("p1"), eq(userId))).thenReturn(info);

        mockMvc.perform(get("/api/libre/connections/p1/sensor").principal(auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serialNumber").value("FA-12345"))
                .andExpect(jsonPath("$.sensorModel").value("FreeStyle Libre 3"))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.daysRemaining").value(9));
    }

    @Test
    @DisplayName("GET /connections/{id}/sensor - upstream error returns 502 JSON")
    void getSensorInfo_serviceThrows_returns502Json() throws Exception {
        when(libreLinkUpService.getSensorInfo(any(), any()))
                .thenThrow(new RuntimeException("Sensor error"));

        mockMvc.perform(get("/api/libre/connections/p1/sensor").principal(auth))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("LibreLinkUp")));
    }

}
