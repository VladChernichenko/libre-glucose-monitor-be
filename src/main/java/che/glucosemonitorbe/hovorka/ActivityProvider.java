package che.glucosemonitorbe.hovorka;

import java.time.LocalDateTime;

/**
 * Supplies the normalized physical-activity intensity {@code a(t) ∈ [0,1]} to the glucose model
 * (0 = at rest, 1 = maximal effort). Decouples the ODE from the activity data source, mirroring
 * {@link che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider}.
 *
 * <p>The {@link #NONE} implementation returns 0 everywhere, which makes the activity term fully inert
 * - the production default while no live activity feed exists.</p>
 */
@FunctionalInterface
public interface ActivityProvider {

    /** Normalized activity intensity at {@code time}; implementations should keep it within [0,1]. */
    double intensityAt(LocalDateTime time);

    /**
     * Normalized intensity of the <em>late</em> post-exercise phase at {@code time}: the delayed
     * second rise in glucose requirement, 7-11 h after a session ended (McMahon et al.,
     * J Clin Endocrinol Metab 2007, doi:10.1210/jc.2006-2263), which the decaying sensitivity tail
     * of {@link ActivityModulation} cannot represent on its own. 0 outside every such window.
     *
     * <p>Defaults to 0, so a provider that does not model it - {@link #NONE} included - leaves the
     * forecast exactly as it was.</p>
     */
    default double lateIntensityAt(LocalDateTime time) {
        return 0.0;
    }

    /** No-op provider: always at rest. With this provider predictions are identical to the un-modulated model. */
    ActivityProvider NONE = time -> 0.0;
}
