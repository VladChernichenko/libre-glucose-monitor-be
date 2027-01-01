package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The app reads a zone-less time as its own wall clock, so hypo times stamped on the server clock
 * must reach it as absolute instants. Otherwise a fresh hypo on a UTC server looks hours old to a
 * phone east of UTC and the rescue prompt is suppressed.
 */
class HypoEventDTOJsonTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void detectedAt_isWrittenAsUtcInstant() throws Exception {
        LocalDateTime serverClock = LocalDateTime.of(2026, 8, 21, 9, 15, 0, 123_456_000);
        HypoEventDTO dto = new HypoEventDTO(UUID.randomUUID(), 3.4, "OPEN", null, serverClock, null);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));

        String expected = serverClock.atZone(ZoneId.systemDefault()).toInstant()
                .truncatedTo(ChronoUnit.SECONDS).toString();
        assertThat(json.get("detectedAt").asText()).isEqualTo(expected).endsWith("Z");
        assertThat(json.get("resolvedAt").isNull()).isTrue();
    }

    @Test
    void resolvedAt_isWrittenAsUtcInstantWhenSet() throws Exception {
        LocalDateTime detected = LocalDateTime.of(2026, 8, 21, 9, 15);
        LocalDateTime resolved = detected.plusMinutes(5);
        HypoEventDTO dto = new HypoEventDTO(UUID.randomUUID(), 3.4, "CONFIRMED", UUID.randomUUID(), detected, resolved);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));

        assertThat(json.get("resolvedAt").asText())
                .isEqualTo(resolved.atZone(ZoneId.systemDefault()).toInstant().toString());
    }
}
