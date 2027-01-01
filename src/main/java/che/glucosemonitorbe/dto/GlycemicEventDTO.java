package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.json.OffsetSecondsSerializer;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.glycemic.EventPresentation;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * API view of a {@link GlycemicEvent}. Glucose is mmol/L. Times carry their offset
 * ({@link UserZones#WIRE_FORMAT}): the event's wall times are on the user's zone, {@code detectedAt}
 * (stamped by {@code @CreationTimestamp}) on the server's.
 */
public record GlycemicEventDTO(
        UUID id,
        String category,
        String detectorCategory,
        String userLabel,
        String displayLabel,
        String direction,
        String phase,
        String state,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime onsetAt,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime windowStart,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime windowEnd,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime resolvesAt,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime detectedAt,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime resolvedAt,
        Double confidence,
        boolean suppressed,
        UUID linkedEventId,
        Double meanResidualMmol,
        Double sigmaMultiple,
        List<String> promptOptions,
        Double expectedMmol,
        Double actualMmol,
        Double insulinUnits,
        Double carbsGrams) {

    /** @param zone the user's zone, on which the event's wall times were recorded */
    public static GlycemicEventDTO from(GlycemicEvent e, ZoneId zone) {
        return new GlycemicEventDTO(e.getId(), e.getCategory().name(),
                e.getDetectorCategory() == null ? null : e.getDetectorCategory().name(),
                e.getUserLabel() == null ? null : e.getUserLabel().name(),
                EventPresentation.displayLabel(e), e.getDirection().name(), e.getPhase().name(), e.getState().name(),
                UserZones.withOffset(e.getOnsetAt(), zone), UserZones.withOffset(e.getWindowStart(), zone),
                UserZones.withOffset(e.getWindowEnd(), zone), UserZones.withOffset(e.getResolvesAt(), zone),
                UserZones.withOffset(e.getDetectedAt(), ZoneId.systemDefault()),
                UserZones.withOffset(e.getResolvedAt(), zone), e.getConfidence(), e.isSuppressed(),
                e.getLinkedEventId(), e.getMeanResidualMmol(), e.getSigmaMultiple(),
                EventPresentation.promptOptions(e).stream().map(Enum::name).toList(),
                e.getExpectedMmol(), e.getActualMmol(), e.getInsulinUnits(), e.getCarbsGrams());
    }
}
