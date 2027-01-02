package che.glucosemonitorbe.sick;

import che.glucosemonitorbe.dto.AuthRequest;
import che.glucosemonitorbe.dto.AuthResponse;
import che.glucosemonitorbe.dto.RegisterRequest;
import che.glucosemonitorbe.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * POST /api/sick-mode/confirm end to end: the phone's morning "Yes, still sick" must reach the
 * service and move last_confirmed_at of the open sick_segment forward (it used to 404, and the
 * segment then lapsed on its own after 48 h).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null"})
class SickModeConfirmEndpointIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired TestRestTemplate rest;
    @Autowired SickSegmentRepository segments;
    @Autowired UserRepository users;
    @Autowired ObjectMapper objectMapper;

    @Test
    void confirmMovesLastConfirmedAtOfTheOpenSegmentForward() throws Exception {
        String username = registerUser();
        String token = login(username);
        UUID userId = users.findByUsername(username).orElseThrow().getId();
        // Started two days ago, last confirmed 40 h ago: 8 h before it would lapse.
        LocalDateTime utcNow = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime lastConfirmed = utcNow.minusHours(40);
        SickSegment open = segments.saveAndFlush(SickSegment.builder().userId(userId).episodeId(UUID.randomUUID())
                .severity(SickSeverity.MILD).startedAt(utcNow.minusHours(48)).declaredAt(utcNow.minusHours(48))
                .lastConfirmedAt(lastConfirmed).build());

        ResponseEntity<String> response = post("/api/sick-mode/confirm", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.get("active").asBoolean()).isTrue();
        assertThat(body.get("confirmationDue").asBoolean()).isFalse();

        SickSegment after = segments.findById(open.getId()).orElseThrow();
        assertThat(after.getEndedAt()).isNull();
        assertThat(after.getEndReason()).isNull();
        // Whatever the user's zone, "now" on their wall clock is well past 40 h ago in UTC.
        assertThat(after.getLastConfirmedAt()).isAfter(lastConfirmed.plusHours(25));
    }

    @Test
    void confirmWithNoOpenSegmentIsBadRequestWithTheJsonErrorBody() throws Exception {
        String token = login(registerUser());

        ResponseEntity<String> response = post("/api/sick-mode/confirm", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.get("status").asInt()).isEqualTo(400);
        assertThat(body.get("path").asText()).isEqualTo("/api/sick-mode/confirm");
    }

    @Test
    void confirmWithoutATokenIsRejected() {
        ResponseEntity<String> response = post("/api/sick-mode/confirm", null);
        assertThat(response.getStatusCode().value()).isIn(401, 403);
    }

    // -- helpers ---------------------------------------------------------------

    private String registerUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        RegisterRequest register = new RegisterRequest();
        register.setUsername("sick_" + suffix);
        register.setEmail("sick+" + suffix + "@example.com");
        register.setFullName("Sick Test");
        register.setPassword("testpass123");
        rest.postForEntity("/api/auth/register", json(register, null), String.class);
        return register.getUsername();
    }

    private String login(String username) {
        AuthRequest login = new AuthRequest();
        login.setUsername(username);
        login.setPassword("testpass123");
        AuthResponse body = rest.postForEntity("/api/auth/login", json(login, null), AuthResponse.class).getBody();
        assertThat(body).isNotNull();
        return body.getAccessToken();
    }

    private ResponseEntity<String> post(String path, String bearer) {
        return rest.postForEntity(path, json(null, bearer), String.class);
    }

    private <T> HttpEntity<T> json(T body, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return new HttpEntity<>(body, headers);
    }
}
