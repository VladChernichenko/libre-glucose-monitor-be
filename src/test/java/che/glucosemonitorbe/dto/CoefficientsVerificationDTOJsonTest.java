package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verification times are stamped on the server clock. The app reads a zone-less time as its own wall
 * clock, so they must reach it as UTC instants or the "verifying new coefficients" window is off by
 * the server-to-phone zone difference.
 */
class CoefficientsVerificationDTOJsonTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void acceptedAtAndVerifiedUntil_areWrittenAsUtcInstants() throws Exception {
        LocalDateTime accepted = LocalDateTime.of(2027, 1, 1, 9, 15, 0, 987_654_000);
        LocalDateTime until = accepted.plusDays(3);
        CoefficientsVerificationDTO dto = new CoefficientsVerificationDTO(true, accepted, until);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));

        assertThat(json.get("acceptedAt").asText())
                .isEqualTo(accepted.atZone(ZoneId.systemDefault()).toInstant().truncatedTo(ChronoUnit.SECONDS).toString())
                .endsWith("Z");
        assertThat(json.get("verifiedUntil").asText())
                .isEqualTo(until.atZone(ZoneId.systemDefault()).toInstant().truncatedTo(ChronoUnit.SECONDS).toString())
                .endsWith("Z");
        assertThat(json.get("active").asBoolean()).isTrue();
    }

    @Test
    void inactive_keepsNullTimes() throws Exception {
        JsonNode json = mapper.readTree(mapper.writeValueAsString(CoefficientsVerificationDTO.inactive()));

        assertThat(json.get("acceptedAt").isNull()).isTrue();
        assertThat(json.get("verifiedUntil").isNull()).isTrue();
    }
}
