package che.glucosemonitorbe.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Documents the JSON the glucose-calculations endpoints return, for the OpenAPI schema only: the
 * controllers still build it as a Map. {@code data} is absent when the feature is switched off.
 */
@Schema(description = "Envelope around the glucose calculations result")
public record GlucoseCalculationsEnvelope(
        @Schema(nullable = true) GlucoseCalculationsResponse data,
        boolean featureEnabled,
        boolean backendMode,
        String message) {
}
