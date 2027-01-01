package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.GlycemicEvent.Category;
import che.glucosemonitorbe.entity.GlycemicEvent.Phase;
import che.glucosemonitorbe.entity.GlycemicEvent.State;
import che.glucosemonitorbe.entity.GlycemicEventHistory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The app reads a zone-less time on the phone's current zone, so these responses send their wall
 * times with the offset of the zone the backend used for the user. The mapper is set up as
 * {@code application.yml} sets Spring's (server zone Europe/London), so a serializer that moved the
 * value onto the context zone would fail here.
 */
class WireTimesJsonTest {

    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow"); // UTC+3, no DST
    private static final LocalDateTime WALL = LocalDateTime.of(2027, 1, 1, 10, 0, 0, 987_000_000);
    private static final String WIRE = "2027-01-01T10:00:00+03:00";

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .setTimeZone(TimeZone.getTimeZone("Europe/London"))
            .setDateFormat(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss"));

    private JsonNode json(Object dto) throws Exception {
        return mapper.readTree(mapper.writeValueAsString(dto));
    }

    private static OffsetDateTime moscow(LocalDateTime wall) {
        return UserZones.withOffset(wall, MOSCOW);
    }

    @Test
    void glycemicEvent_wallTimesCarryTheUsersOffset_detectedAtTheServers() throws Exception {
        LocalDateTime detected = LocalDateTime.of(2027, 1, 1, 7, 5, 30);
        GlycemicEvent e = GlycemicEvent.builder().id(UUID.randomUUID()).userId(UUID.randomUUID())
                .category(Category.UNLOGGED_FOOD).detectorCategory(Category.UNLOGGED_FOOD)
                .direction(Category.UNLOGGED_FOOD.direction()).phase(Phase.FINAL).state(State.OPEN)
                .onsetAt(WALL).windowStart(WALL.minusMinutes(10)).windowEnd(WALL.plusMinutes(50))
                .detectedAt(detected).meanResidualMmol(3.0).build();

        JsonNode j = json(GlycemicEventDTO.from(e, MOSCOW));

        assertThat(j.get("onsetAt").asText()).isEqualTo(WIRE);
        assertThat(j.get("windowStart").asText()).isEqualTo("2027-01-01T09:50:00+03:00");
        assertThat(j.get("windowEnd").asText()).isEqualTo("2027-01-01T10:50:00+03:00");
        assertThat(j.get("resolvesAt").isNull()).isTrue();
        assertThat(j.get("resolvedAt").isNull()).isTrue();
        // @CreationTimestamp stamps the JVM clock, so its offset is the server's, not the user's.
        assertThat(OffsetDateTime.parse(j.get("detectedAt").asText()).toInstant())
                .isEqualTo(detected.atZone(ZoneId.systemDefault()).toInstant());
    }

    @Test
    void glycemicEvent_resolvedAtCarriesTheUsersOffset() throws Exception {
        GlycemicEvent e = GlycemicEvent.builder().id(UUID.randomUUID()).userId(UUID.randomUUID())
                .category(Category.UNLOGGED_FOOD).direction(Category.UNLOGGED_FOOD.direction())
                .phase(Phase.PROVISIONAL).state(State.CONFIRMED).onsetAt(WALL).windowStart(WALL)
                .windowEnd(WALL).resolvesAt(WALL.plusHours(6)).resolvedAt(WALL.plusHours(1))
                .meanResidualMmol(3.0).build();

        JsonNode j = json(GlycemicEventDTO.from(e, MOSCOW));

        assertThat(j.get("resolvesAt").asText()).isEqualTo("2027-01-01T16:00:00+03:00");
        assertThat(j.get("resolvedAt").asText()).isEqualTo("2027-01-01T11:00:00+03:00");
        assertThat(j.get("detectedAt").isNull()).isTrue();
    }

    @Test
    void glycemicEventHistory_atCarriesTheUsersOffset() throws Exception {
        GlycemicEventHistory h = GlycemicEventHistory.builder().eventId(UUID.randomUUID()).userId(UUID.randomUUID())
                .at(WALL).kind(GlycemicEventHistory.Kind.CONFIRMED).actor(GlycemicEventHistory.Actor.USER).build();

        assertThat(json(GlycemicEventHistoryDTO.from(h, MOSCOW)).get("at").asText()).isEqualTo(WIRE);
    }

    @Test
    void utcUser_getsZ() throws Exception {
        GlycemicEventHistory h = GlycemicEventHistory.builder().at(WALL)
                .kind(GlycemicEventHistory.Kind.CONFIRMED).actor(GlycemicEventHistory.Actor.USER).build();

        assertThat(json(GlycemicEventHistoryDTO.from(h, java.time.ZoneOffset.UTC)).get("at").asText())
                .isEqualTo("2027-01-01T10:00:00Z");
    }

    @Test
    void twinAnchorAndForecast_timesCarryTheUsersOffset() throws Exception {
        ForecastAnchorDTO anchor = new ForecastAnchorDTO(UUID.randomUUID(), moscow(WALL), "Lunch", 40.0, null);
        AnchorForecastDTO f = new AnchorForecastDTO(anchor, 6.2,
                List.of(new AnchorForecastDTO.Point(5, moscow(WALL.plusMinutes(5)), 6.3, 6.0, 6.6)),
                List.of(new AnchorForecastDTO.Reading(moscow(WALL.minusMinutes(5)), 6.1)),
                List.of(new AnchorForecastDTO.Marker(moscow(WALL), "CARBS", 40.0)),
                List.of(new AnchorForecastDTO.Check(60, 6.0, null, null)), 0.8, true);

        JsonNode j = json(f);

        assertThat(json(anchor).get("time").asText()).isEqualTo(WIRE);
        assertThat(j.get("anchor").get("time").asText()).isEqualTo(WIRE);
        assertThat(j.get("forecast").get(0).get("time").asText()).isEqualTo("2027-01-01T10:05:00+03:00");
        assertThat(j.get("actual").get(0).get("time").asText()).isEqualTo("2027-01-01T09:55:00+03:00");
        assertThat(j.get("markers").get(0).get("time").asText()).isEqualTo(WIRE);
    }

    @Test
    void injectionSites_timesCarryTheUsersOffset_unusedZoneStaysNull() throws Exception {
        InjectionSitesDTO dto = new InjectionSitesDTO(
                List.of(new InjectionSitesDTO.Zone("abd_ur", "Belly, upper right", moscow(WALL), "USED_24H"),
                        new InjectionSitesDTO.Zone("thigh_l", "Thigh, left", moscow(null), "FREE")),
                "abd_ul", null,
                List.of(new InjectionSitesDTO.Recent(UUID.randomUUID(), moscow(WALL), "abd_ur", 2.0, false)));

        JsonNode j = json(dto);

        assertThat(j.get("zones").get(0).get("lastUsedAt").asText()).isEqualTo(WIRE);
        assertThat(j.get("zones").get(1).get("lastUsedAt").isNull()).isTrue();
        assertThat(j.get("recent").get(0).get("time").asText()).isEqualTo(WIRE);
    }
}
