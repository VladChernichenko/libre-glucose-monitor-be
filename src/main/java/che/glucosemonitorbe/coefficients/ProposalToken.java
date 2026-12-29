package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.dto.IsfMealWindowSuggestionDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;

/**
 * A digest of what a suggestion showed: the coefficients it starts from, every window's proposed
 * values and, for the twin, the fit they come from. An accept that echoes another one is refused.
 */
public final class ProposalToken {

    private ProposalToken() {}

    /** @param twinFittedAt the twin's fit time; null for history proposals */
    public static String of(UserSettingsDTO settings, LocalDateTime twinFittedAt,
                            List<IsfMealWindowSuggestionDTO.WindowProposal> windows) {
        StringBuilder shown = new StringBuilder()
                .append(CoefficientSet.of(settings)).append(settings.getIsf()).append(twinFittedAt);
        for (IsfMealWindowSuggestionDTO.WindowProposal w : windows) {
            shown.append('|').append(w.getMealWindow()).append(' ').append(w.getProposedIsf())
                    .append(' ').append(w.getProposedGramsPerUnit()).append(' ').append(w.getProposedCsf());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(shown.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
