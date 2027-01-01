package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.dto.json.OffsetSecondsSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A logged note the empirical twin forecasts from: a rapid dose, a meal or fast sugar.
 * {@code time} is the user's local wall time with its offset.
 *
 * @param label  the note's comment, else its detailed input, else its meal name
 * @param carbs  grams of carbs on the note; null when none
 * @param insulin rapid-insulin units on the note; null when none
 */
public record ForecastAnchorDTO(
        UUID noteId,
        @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime time,
        String label,
        Double carbs,
        Double insulin
) {}
