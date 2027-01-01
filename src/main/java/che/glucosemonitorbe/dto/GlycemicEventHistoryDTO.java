package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.json.OffsetSecondsSerializer;
import che.glucosemonitorbe.entity.GlycemicEventHistory;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.OffsetDateTime;
import java.time.ZoneId;

/** One row of an event's timeline: detected -> resolved -> the user's answer. {@code at} carries its offset. */
public record GlycemicEventHistoryDTO(
        String kind,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime at,
        String categoryBefore,
        String categoryAfter,
        Double confidence,
        String actor,
        String reason) {

    /** @param zone the user's zone, on which the recorder stamped {@code at} */
    public static GlycemicEventHistoryDTO from(GlycemicEventHistory h, ZoneId zone) {
        return new GlycemicEventHistoryDTO(h.getKind().name(), UserZones.withOffset(h.getAt(), zone),
                h.getCategoryBefore() == null ? null : h.getCategoryBefore().name(),
                h.getCategoryAfter() == null ? null : h.getCategoryAfter().name(),
                h.getConfidence(), h.getActor().name(), h.getReason());
    }
}
