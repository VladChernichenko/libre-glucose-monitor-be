package che.glucosemonitorbe.dto;

import java.time.LocalDateTime;

/**
 * Whether the user's dosing coefficients (ISF, carb coefficient, carb ratio) were accepted so recently
 * that the forecast built on them is still being verified. The forecast stays visible; clients add a
 * "verifying new coefficients" note while {@code active}.
 *
 * @param active        now is before {@code verifiedUntil}
 * @param acceptedAt    when the user last accepted new coefficients; null if never
 * @param verifiedUntil acceptedAt + verification period; null if never accepted
 */
public record CoefficientsVerificationDTO(boolean active, LocalDateTime acceptedAt, LocalDateTime verifiedUntil) {

    public static CoefficientsVerificationDTO inactive() {
        return new CoefficientsVerificationDTO(false, null, null);
    }
}
