package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.dto.json.JvmLocalAsInstantSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Whether the user's dosing coefficients (ISF, carb coefficient, carb ratio) were accepted so recently
 * that the forecast built on them is still being verified, and what the verification found. The forecast
 * stays visible; clients add a "verifying new coefficients" note while {@code active}.
 *
 * <p>Everything after {@code verifiedUntil} is null without a verification record (feature off, or
 * accepted before it existed).
 *
 * <p>{@code acceptedAt} and {@code verifiedUntil} are stamped on the server clock, so they go out as
 * UTC instants (for example {@code 2027-01-01T08:15:00Z}). Sent zone-less, a phone east of the server
 * read them as its own wall time and showed the verification window ending hours early.
 *
 * @param active        the verification is running (without a record: now is before {@code verifiedUntil})
 * @param acceptedAt    when the user last accepted new coefficients; null if never
 * @param verifiedUntil when the verification is due; null if never accepted
 * @param status        RUNNING, AWAITING_DECISION, CLOSED_KEPT, CLOSED_RESTORED or CANCELLED
 * @param verdict       BETTER, WORSE, SAME or NOT_ENOUGH_DATA; null while unjudged and after a hypo trigger
 * @param hypoTriggered the decision is asked because of more hypos, not because of the forecast
 * @param comparedPairs forecasts compared; null if none were yet
 * @param errorOldMmol  mean forecast error with the previous coefficients; null unless compared
 * @param errorNewMmol  mean forecast error with the new coefficients; null unless compared
 * @param hypoBefore    hypos in the same length of time before acceptance; null until first written
 * @param hypoAfter     hypos since acceptance; null until first written
 * @param id            the verification record, so a client shows a result once
 */
public record CoefficientsVerificationDTO(boolean active,
                                          @JsonSerialize(using = JvmLocalAsInstantSerializer.class) LocalDateTime acceptedAt,
                                          @JsonSerialize(using = JvmLocalAsInstantSerializer.class) LocalDateTime verifiedUntil,
                                          String status, String verdict, Boolean hypoTriggered,
                                          Integer comparedPairs, Double errorOldMmol, Double errorNewMmol,
                                          Integer hypoBefore, Integer hypoAfter, UUID id) {

    public CoefficientsVerificationDTO(boolean active, LocalDateTime acceptedAt, LocalDateTime verifiedUntil) {
        this(active, acceptedAt, verifiedUntil, null, null, null, null, null, null, null, null, null);
    }

    public static CoefficientsVerificationDTO inactive() {
        return new CoefficientsVerificationDTO(false, null, null);
    }
}
