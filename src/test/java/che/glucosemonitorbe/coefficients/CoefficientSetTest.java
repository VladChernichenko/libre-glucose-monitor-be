package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.dto.UserSettingsDTO;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CoefficientSetTest {

    private static UserSettingsDTO settings() {
        UserSettingsDTO s = new UserSettingsDTO(UUID.randomUUID(), UUID.randomUUID(), 1.7, 45, 240, 80.0,
                2.1, 2.2, 2.3, 2.4);
        s.setCsfBreakfast(1.1);
        s.setCsfLunch(1.2);
        s.setCsfDinner(1.3);
        s.setCsfNight(1.4);
        return s;
    }

    @Test
    void applyToWritesNullsOverExistingValues() {
        CoefficientSet empty = new CoefficientSet(null, null, null, null, null, null, null, null);

        UserSettingsDTO result = empty.applyTo(settings());

        assertThat(CoefficientSet.of(result)).isEqualTo(empty);
    }

    @Test
    void applyToLeavesOtherSettingsAndTheSourceUntouched() {
        UserSettingsDTO source = settings();
        CoefficientSet set = new CoefficientSet(3.1, 3.2, 3.3, 3.4, 4.1, 4.2, 4.3, 4.4);

        UserSettingsDTO result = set.applyTo(source);

        assertThat(CoefficientSet.of(result)).isEqualTo(set);
        assertThat(result).isNotSameAs(source);
        assertThat(result.getUserId()).isEqualTo(source.getUserId());
        assertThat(result.getIsf()).isEqualTo(1.7);
        assertThat(result.getBodyWeightKg()).isEqualTo(80.0);
        assertThat(CoefficientSet.of(source))
                .isEqualTo(new CoefficientSet(2.1, 2.2, 2.3, 2.4, 1.1, 1.2, 1.3, 1.4));
    }

    @Test
    void sameAsIgnoresRoundingAndRejectsNullAgainstValue() {
        CoefficientSet base = withIsfBreakfast(2.0);

        assertThat(base.sameAs(withIsfBreakfast(2.001))).isTrue();
        assertThat(base.sameAs(withIsfBreakfast(2.006))).isFalse();
        assertThat(base.sameAs(withIsfBreakfast(null))).isFalse();
        assertThat(withIsfBreakfast(null).sameAs(base)).isFalse();
        assertThat(withIsfBreakfast(null).sameAs(withIsfBreakfast(null))).isTrue();
    }

    private static CoefficientSet withIsfBreakfast(Double value) {
        return new CoefficientSet(value, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0);
    }
}
