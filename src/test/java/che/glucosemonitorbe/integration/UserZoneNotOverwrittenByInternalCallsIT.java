package che.glucosemonitorbe.integration;

import che.glucosemonitorbe.dto.AuthRequest;
import che.glucosemonitorbe.dto.AuthResponse;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.RegisterRequest;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The user's zone in user_settings belongs to their device. Only the client's dashboard call may
 * record it; an internal calculation (alert scans from GlucoseAnomalyDetector, chat, snapshots)
 * must leave it alone even when it carries the server's zone, as the alert scan used to.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.features.glucose-calculations-enabled=true")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null", "rawtypes"})
class UserZoneNotOverwrittenByInternalCallsIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired TestRestTemplate rest;
    @Autowired UserRepository users;
    @Autowired UserSettingsRepository settings;
    @Autowired GlucoseCalculationsService calculations;

    @Test
    void internalCalculationWithTheServersZoneLeavesTheUsersZoneAsTheDeviceSentIt() {
        String username = registerUser();
        HttpHeaders auth = login(username);
        UUID userId = users.findByUsername(username).orElseThrow().getId();

        // 1. The phone's dashboard call records the device's zone.
        assertThat(dashboard(auth, "Asia/Tbilisi", 240).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertZone(userId, "Asia/Tbilisi", 240);

        // 2. A background calculation built the way the alert scan used to: the server's zone.
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/London"));
            calculations.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                    .currentGlucose(6.5)
                    .userId(username)
                    .includePredictionFactors(true)
                    .clientTimeInfo(ClientTimeInfo.builder()
                            .timestamp(LocalDateTime.now().toString())
                            .timezone("Europe/London")
                            .timezoneOffset(0)
                            .locale("en-US")
                            .build())
                    .build());
        } finally {
            TimeZone.setDefault(original);
        }
        assertZone(userId, "Asia/Tbilisi", 240);

        // 3. The client path still records a real change (the user travelled).
        assertThat(dashboard(auth, "America/New_York", -300).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertZone(userId, "America/New_York", -300);
    }

    private void assertZone(UUID userId, String zone, int offset) {
        UserSettings row = settings.findByUserId(userId).orElseThrow();
        assertThat(row.getTimezone()).isEqualTo(zone);
        assertThat(row.getUtcOffsetMinutes()).isEqualTo(offset);
    }

    private ResponseEntity<Map> dashboard(HttpHeaders auth, String zone, int offset) {
        Map<String, Object> body = Map.of(
                "currentGlucose", 6.5,
                "clientTimeInfo", Map.of(
                        "timestamp", LocalDateTime.now().withNano(0).toString(),
                        "timezone", zone,
                        "timezoneOffset", offset,
                        "locale", "en-US"));
        return rest.postForEntity("/api/glucose-calculations/", new HttpEntity<>(body, auth), Map.class);
    }

    private String registerUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        RegisterRequest register = new RegisterRequest();
        register.setUsername("tz_" + suffix);
        register.setEmail("tz+" + suffix + "@example.com");
        register.setFullName("Zone Test");
        register.setPassword("testpass123");
        rest.postForEntity("/api/auth/register", json(register), String.class);
        return register.getUsername();
    }

    private HttpHeaders login(String username) {
        AuthRequest login = new AuthRequest();
        login.setUsername(username);
        login.setPassword("testpass123");
        AuthResponse body = rest.postForEntity("/api/auth/login", json(login), AuthResponse.class).getBody();
        assertThat(body).isNotNull();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(body.getAccessToken());
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static <T> HttpEntity<T> json(T body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
