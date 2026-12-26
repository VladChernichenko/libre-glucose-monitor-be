package che.glucosemonitorbe.sick;

import java.util.Optional;

/**
 * Illness severity levels. SEVERE_UNRESPONSIVE is reachable only by accepting a step-up proposal.
 *
 * <p>Each level scales the effective ISF, and because the carb ratio is derived from it
 * ({@code CR = 10 x ISF / CSF}), the multiplier moves the meal dose in the same proportion as the
 * correction dose. So 0.50 means each unit does half as much, which is a doubling of insulin need,
 * and 0.40 implies +150%. Published sick-day guidance works in supplemental correction doses of
 * roughly 5-20% of total daily dose per step rather than in multiples of need
 * (Mukherjee et al., Diabetes Metab Syndr 2021, doi:10.1016/j.dsx.2021.04.018; Laffel et al.,
 * ISPAD guideline, Pediatr Diabetes 2018, doi:10.1111/pedi.12741), and the 2026-12-24 model review
 * found no study supporting a fixed x2 or x2.5. {@link #isfMultiplierFloor} exists so that ceiling
 * can be lowered without editing these values.</p>
 */
public enum SickSeverity {
    MILD(0.85, 0.0),
    MODERATE(0.70, 0.15),
    SEVERE(0.50, 0.30),
    SEVERE_UNRESPONSIVE(0.40, 0.30);

    /**
     * Floor applied to {@link #isfMultiplier()}, which caps how much extra insulin illness can ask
     * for. 0 leaves every level exactly as declared, which is the default: raising the floor
     * <em>lowers</em> the insulin an ill user is advised to take, and getting that wrong in the
     * other direction risks ketoacidosis, so it is not a change to make on a literature review
     * alone. Set it only with clinical advice.
     *
     * <p>{@code -Dsick.isfMultiplierFloor=0.70} implements the review's suggestion of stopping at
     * moderate: SEVERE and SEVERE_UNRESPONSIVE then ask for the same 1.43x insulin as MODERATE,
     * while keeping their own higher basal reference and their own step-up behaviour.</p>
     */
    public static volatile double isfMultiplierFloor = Double.parseDouble(
            System.getProperty("sick.isfMultiplierFloor", "0"));

    private final double isfMultiplier;
    private final double basalNeed;

    SickSeverity(double isfMultiplier, double basalNeed) {
        this.isfMultiplier = isfMultiplier;
        this.basalNeed = basalNeed;
    }

    /** The multiplier in force, which is the declared one unless {@link #isfMultiplierFloor} caps it. */
    public double isfMultiplier() {
        return Math.max(isfMultiplierFloor, this.isfMultiplier);
    }

    /** The multiplier as declared for this level, before any floor. */
    public double declaredIsfMultiplier() {
        return isfMultiplier;
    }

    public double basalNeed() {
        return basalNeed;
    }

    public Optional<SickSeverity> next() {
        return switch (this) {
            case MILD -> Optional.of(MODERATE);
            case MODERATE -> Optional.of(SEVERE);
            case SEVERE -> Optional.of(SEVERE_UNRESPONSIVE);
            case SEVERE_UNRESPONSIVE -> Optional.empty();
        };
    }

    public boolean selectable() {
        return this != SEVERE_UNRESPONSIVE;
    }
}
