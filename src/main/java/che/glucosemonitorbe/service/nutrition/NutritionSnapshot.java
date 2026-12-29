package che.glucosemonitorbe.service.nutrition;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

// Stored snapshots may still carry the removed preBolusPauseMinutes; never fail on them.
@JsonIgnoreProperties(ignoreUnknown = true)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NutritionSnapshot {
    public static final String UNREADABLE_LABEL = "UNREADABLE_LABEL";
    private String absorptionMode; // DEFAULT_DECAY | GI_GL_ENHANCED
    private String source; // SPOONACULAR | MANUAL_CARBS | AR_OFF
    private Double confidence;
    private Double totalCarbs;
    private Double fiber;
    private Double protein;
    private Double fat;
    private Double estimatedGi;
    private Double glycemicLoad;
    /** True when the portion weight was a typical serving or a photo estimate, not a stated weight. */
    private Boolean massEstimated;
    private String absorptionSpeedClass; // FAST | MEDIUM | SLOW | DEFAULT
    // Empirical-twin flags; null = neutral (ordinary meal curve, no slow split)
    private Boolean fattyMeal;
    private Boolean fruit;
    private List<String> normalizedFoods;
    /** What the numbers of a labelled or saved product are and for what weight, for the card. */
    private String labelNote;
    /** Composed items whose GI is borrowed from a similar food, as "<item> \u2190 <donor>". */
    @Builder.Default
    private List<String> giBorrowedFoods = new ArrayList<>();

    /**
     * Items matched only by guessing from part of the name, as "<item> → <catalog food>"
     * ("dried apricots → apricot"): their numbers may be for a different food and should be checked.
     */
    @Builder.Default
    private List<String> inexactMatches = new ArrayList<>();

    // Per-food breakdown from AR volume scan (null for non-AR sources)
    private List<FoodMassBreakdown> foodMassBreakdown;

    // Glycemic response pattern fields (populated after photo analysis)
    private String patternName;           // e.g. "Double Wave", "Fast Spike"
    private String bolusStrategy;         // Normal | Extended | Dual Wave
    private Double suggestedDurationHours; // expected glucose elevation window
    private Integer mealSequencingPriority; // 1=eat first, 3=eat last
    private String curveDescription;      // human-readable curve explanation

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FoodMassBreakdown {
        private String label;
        /** Catalog food id for an exact or USDA match; null for a guessed match, an OFF product or no match. */
        private Long foodId;
        /** Grams used; null when the mass is unknown (so clients show no "0 g"). */
        private Double massG;
        private double carbs;
        private double fat;
        private double protein;
        private double fiber;
        private double gi;
        /** Matched OFF product name, or null if keyword fallback was used */
        private String offProductName;
        private double confidence;
    }
}
