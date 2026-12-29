package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.dto.UserSettingsDTO;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * A past forecast to recompute with given dosing settings.
 *
 * @param at           the forecast's moment in the user's wall time, the clock {@code notes.timestamp} is on
 * @param instant      the same moment as an absolute instant, the clock CGM readings are on
 * @param startGlucose the glucose the forecast started from [mmol/L]
 * @param settings     the settings to forecast with; the stored ones are not read
 */
public record ReplayInput(UUID userId, String username, LocalDateTime at, Instant instant,
                          double startGlucose, UserSettingsDTO settings) {

    /** A missing moment must fail here: the shared calculation reads "no instant" as a live forecast. */
    public ReplayInput {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(instant, "instant");
        Objects.requireNonNull(settings, "settings");
    }
}
