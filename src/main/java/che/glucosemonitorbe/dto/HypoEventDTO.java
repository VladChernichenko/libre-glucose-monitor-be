package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.dto.json.JvmLocalAsInstantSerializer;
import che.glucosemonitorbe.entity.HypoEvent;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * API view of a {@link HypoEvent}. Glucose is mmol/L; the client converts for display.
 *
 * <p>{@code detectedAt} and {@code resolvedAt} stay server-clock {@link LocalDateTime} in Java, as
 * the age-out checks compare them with {@code LocalDateTime.now()}. In JSON they are written as UTC
 * instants, because the app treats a zone-less time as its own wall clock.
 */
public record HypoEventDTO(
        UUID id,
        Double triggerGlucoseMmol,
        String state,
        UUID noteId,
        @JsonSerialize(using = JvmLocalAsInstantSerializer.class) LocalDateTime detectedAt,
        @JsonSerialize(using = JvmLocalAsInstantSerializer.class) LocalDateTime resolvedAt) {

    public static HypoEventDTO from(HypoEvent e) {
        return new HypoEventDTO(
                e.getId(),
                e.getTriggerGlucoseMmol(),
                e.getState().name(),
                e.getNoteId(),
                e.getDetectedAt(),
                e.getResolvedAt());
    }
}
