package che.glucosemonitorbe.domain;

/**
 * Single definition of the mg/dL to mmol/L glucose conversion.
 *
 * <p>Every mg/dL to mmol/L conversion in the backend goes through this constant. Glucose
 * conversion is a medical calculation; one definition removes the chance of copies drifting apart
 * (they were 18.0, 18.016, 18.018 and 18.0182 before).
 */
public final class GlucoseConversion {

    private GlucoseConversion() {}

    /**
     * mg/dL per mmol/L of glucose: 18.018, the factor the iOS app, the watch and the widget use
     * ({@code GlucoseUnit.mgdlPerMmol}), so a value converted here and on the phone reads the same.
     */
    public static final double MGDL_PER_MMOL = 18.018;

    public static double mgdlToMmol(double mgdl) {
        return mgdl / MGDL_PER_MMOL;
    }

    public static double mmolToMgdl(double mmol) {
        return mmol * MGDL_PER_MMOL;
    }
}
