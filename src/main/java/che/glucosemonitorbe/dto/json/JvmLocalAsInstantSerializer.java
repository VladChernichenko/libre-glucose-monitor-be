package che.glucosemonitorbe.dto.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * Writes a {@link LocalDateTime} stamped on the server's own clock (for example by
 * {@code @CreationTimestamp}) as an absolute UTC instant, such as {@code 2027-01-01T08:15:00Z}.
 *
 * <p>Without a zone, clients read such a value as their own wall time, so a server on UTC and a
 * phone on UTC+4 disagree by four hours. Seconds precision keeps the value parseable by clients
 * that accept ISO-8601 with or without fractional seconds.
 */
public class JvmLocalAsInstantSerializer extends JsonSerializer<LocalDateTime> {

    @Override
    public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        gen.writeString(value.atZone(ZoneId.systemDefault()).toInstant()
                .truncatedTo(ChronoUnit.SECONDS).toString());
    }
}
