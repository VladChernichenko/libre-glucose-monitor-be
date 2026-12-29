package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.hovorka.learning.TwinScales;

/**
 * Writes the digital twin's learned scales as the user's own coefficients. The forecast applies
 * {@code isfScale} to every dose's ISF and {@code agScale} to every meal's size, and a meal's size is
 * set by CSF alone (ISF cancels out of {@code HovorkaGlucosePredictionService.mealWindowFactor}
 * times {@code HovorkaParameters.aG()}), so the same forecast comes from {@code ISF x isfScale} and
 * {@code CSF x agScale} with a neutral twin.
 */
public final class TwinConversion {

    /**
     * @param isf          the new ISF [mmol/L per unit]
     * @param gramsPerUnit the new calculated ratio {@code 10 * isf / csf}; null without a CSF
     * @param csf          the new carb coefficient [mmol/L per 10 g]; null without a current one
     */
    public record Converted(double isf, Double gramsPerUnit, Double csf) {}

    private TwinConversion() {}

    /**
     * Converts the scales into new coefficients. ISF and the ratio (not CSF, which follows from
     * them) each move at most {@code stepCap} (0.2 = 20%) from their current values.
     */
    public static Converted convert(double isf, Double csf, double isfScale, double agScale, double stepCap) {
        // The forecast clamps the scales, so only the clamped values are what the twin ran with.
        double s = TwinScales.clamp(isfScale);
        double newIsf = capped(isf * s, isf, stepCap);
        if (csf == null || csf <= 0) {
            return new Converted(newIsf, null, null);
        }
        double ratio = 10.0 * isf / csf;
        double newRatio = capped(10.0 * isf * s / (csf * TwinScales.clamp(agScale)), ratio, stepCap);
        return new Converted(newIsf, newRatio, 10.0 * newIsf / newRatio);
    }

    private static double capped(double target, double current, double stepCap) {
        return Math.max(current * (1.0 - stepCap), Math.min(current * (1.0 + stepCap), target));
    }
}
