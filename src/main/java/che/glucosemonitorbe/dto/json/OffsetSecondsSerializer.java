package che.glucosemonitorbe.dto.json;

import che.glucosemonitorbe.domain.UserZones;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

import java.io.IOException;
import java.time.OffsetDateTime;

/**
 * Writes an {@link OffsetDateTime} as {@link UserZones#WIRE_FORMAT}, keeping its own offset, e.g.
 * {@code 2027-01-01T10:00:00+03:00}.
 *
 * <p>Jackson's default would move the value onto {@code spring.jackson.time-zone} (the server's
 * zone), so the offset the backend chose for the user would be lost.
 */
public class OffsetSecondsSerializer extends JsonSerializer<OffsetDateTime> {

    @Override
    public void serialize(OffsetDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        gen.writeString(UserZones.WIRE_FORMAT.format(value));
    }
}
