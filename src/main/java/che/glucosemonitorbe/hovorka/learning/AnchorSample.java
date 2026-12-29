package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.MealWindow;

/**
 * One (predicted, actual) comparison produced by replaying the Hovorka model from a historical
 * anchor. Many samples per anchor - one for each emitted horizon that has a matching actual CGM
 * reading.
 *
 * @param horizonMin   minutes from the anchor to this point (e.g. 30, 60, 120...)
 * @param predicted    model-predicted glucose at the horizon [mmol/L]
 * @param actual       the CGM reading that actually occurred at the horizon [mmol/L]
 * @param baseline     glucose at the anchor [mmol/L] - the naive "no-change" persistence forecast
 * @param regime       physiological context of the anchor (for gating / attribution)
 * @param hourOfDay    clock hour (0-23) of the predicted point - key for the {@link ResidualBiasModel}
 * @param window       meal window of the dose at {@code eventMs}, in the user's zone; null without one
 * @param eventMs      time of the trusted correction or bolused meal driving the anchor, when its data
 *                     are reliable enough to fit a per-window scale from; null otherwise
 */
public record AnchorSample(
        int horizonMin,
        double predicted,
        double actual,
        double baseline,
        Regime regime,
        int hourOfDay,
        MealWindow window,
        Long eventMs
) {
    /** A sample that no reliable event drives. */
    public AnchorSample(int horizonMin, double predicted, double actual, double baseline,
                        Regime regime, int hourOfDay) {
        this(horizonMin, predicted, actual, baseline, regime, hourOfDay, null, null);
    }

    /** Prediction error [mmol/L]: model minus reality. Positive = model over-predicted. */
    public double error() {
        return predicted - actual;
    }

    /** Absolute prediction error [mmol/L]. */
    public double absError() {
        return Math.abs(error());
    }
}
