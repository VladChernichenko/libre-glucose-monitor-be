package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.dto.UserSettingsDTO;
import jakarta.persistence.Embeddable;

/** The per-meal-window ISF overrides and carb coefficients; null means "not set" and is a value of its own. */
@Embeddable
public record CoefficientSet(Double isfBreakfast, Double isfLunch, Double isfDinner, Double isfNight,
                             Double csfBreakfast, Double csfLunch, Double csfDinner, Double csfNight) {

    static final CoefficientSet EMPTY = new CoefficientSet(null, null, null, null, null, null, null, null);

    /** Stored coefficients are compared with this tolerance, to ignore rounding on the way through clients. */
    private static final double TOLERANCE = 0.005;

    public static CoefficientSet of(UserSettingsDTO s) {
        return new CoefficientSet(s.getIsfBreakfast(), s.getIsfLunch(), s.getIsfDinner(), s.getIsfNight(),
                s.getCsfBreakfast(), s.getCsfLunch(), s.getCsfDinner(), s.getCsfNight());
    }

    /** A copy of {@code base} with all eight coefficients replaced, nulls included; {@code base} is not modified. */
    public UserSettingsDTO applyTo(UserSettingsDTO base) {
        UserSettingsDTO copy = base.withSickProfile(base.getSickProfile());
        copy.setIsfBreakfast(isfBreakfast);
        copy.setIsfLunch(isfLunch);
        copy.setIsfDinner(isfDinner);
        copy.setIsfNight(isfNight);
        copy.setCsfBreakfast(csfBreakfast);
        copy.setCsfLunch(csfLunch);
        copy.setCsfDinner(csfDinner);
        copy.setCsfNight(csfNight);
        return copy;
    }

    public boolean sameAs(CoefficientSet other) {
        return same(isfBreakfast, other.isfBreakfast) && same(isfLunch, other.isfLunch)
                && same(isfDinner, other.isfDinner) && same(isfNight, other.isfNight)
                && same(csfBreakfast, other.csfBreakfast) && same(csfLunch, other.csfLunch)
                && same(csfDinner, other.csfDinner) && same(csfNight, other.csfNight);
    }

    /** True when some window has no ISF override, so the base ISF is what applies there. */
    public boolean hasUnsetIsfWindow() {
        return isfBreakfast == null || isfLunch == null || isfDinner == null || isfNight == null;
    }

    /** {@link #sameAs} for a single value. */
    public static boolean same(Double a, Double b) {
        return (a == null || b == null) ? a == b : Math.abs(a - b) <= TOLERANCE;
    }
}
