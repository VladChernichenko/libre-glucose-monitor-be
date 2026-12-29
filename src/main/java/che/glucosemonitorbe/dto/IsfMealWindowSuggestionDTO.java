package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class IsfMealWindowSuggestionDTO {

    /** Whether the client should show the morning banner right now. */
    private boolean show;

    /** Reason the banner is hidden (for debugging / analytics); null when show=true. */
    private String suppressReason;

    private boolean twinReady;
    private boolean twinApplied;
    /** Where the proposals come from: "TWIN" or "HISTORY". */
    private String source;
    /** Identifies the shown proposals; sent back on accept so that nothing unseen is applied. */
    private String proposalToken;

    private List<WindowProposal> windows;

    private Integer historyDays;
    private Double minWeightedSamples;
    private Integer cadenceDays;
    private LocalDateTime nextEligibleAt;
    /** Why accept is refused right now: "verification" (running) or "decision" (awaiting the user) or "basal_first" (the long-acting dose comes first); null otherwise. */
    private String applyBlockedReason;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WindowProposal {
        private String mealWindow;
        private Double proposedIsf;
        private Double currentIsf;
        private boolean hasData;
        private Double weightedSamples;
        /** The window's current g/U from settings; null when the window has no ratio. */
        private Double currentGramsPerUnit;
        /** Learned g/U proposal, step-capped against the current value; null when there is no data. */
        private Double proposedGramsPerUnit;
        /** The window's current carb coefficient [mmol/L per 10 g]; null when unset. */
        private Double currentCsf;
        /** The coefficient that gives {@link #proposedGramsPerUnit} against the proposed (else current) ISF; null when no ratio proposal or out of the 0.2-10 range. */
        private Double proposedCsf;
        /** The g/U this window will have after accept: 10 x (proposed ISF, else current) / (proposed CSF, else current); null without a coefficient. */
        private Double impliedGramsPerUnit;
        private boolean ratioHasData;
        private Integer ratioSamples;
    }
}
