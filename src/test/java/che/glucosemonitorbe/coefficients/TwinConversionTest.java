package che.glucosemonitorbe.coefficients;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class TwinConversionTest {

    /** The ratio moves 22% here, so the cap is set wide enough to show the conversion itself. */
    @Test
    void convertsIsfAndCsf() {
        TwinConversion.Converted c = TwinConversion.convert(2.0, 2.0, 1.1, 0.9, 0.25);

        assertThat(c.isf()).isCloseTo(2.2, within(1e-9));
        assertThat(c.csf()).isCloseTo(1.8, within(1e-9));
        assertThat(c.gramsPerUnit()).isCloseTo(12.2, within(0.05));
    }

    @Test
    void ratioAlonePastTheCapIsHeldAt20Percent() {
        TwinConversion.Converted c = TwinConversion.convert(2.0, 2.0, 1.1, 0.9, 0.2);

        assertThat(c.isf()).isCloseTo(2.2, within(1e-9));
        assertThat(c.gramsPerUnit()).isCloseTo(12.0, within(1e-9));
        assertThat(c.csf()).isCloseTo(10.0 * 2.2 / 12.0, within(1e-9));
    }

    @Test
    void capsIsfAndRatioAt20Percent() {
        TwinConversion.Converted c = TwinConversion.convert(2.0, 2.0, 1.6, 0.5, 0.2);

        assertThat(c.isf()).isCloseTo(2.4, within(1e-9));
        assertThat(c.gramsPerUnit()).isBetween(8.0, 12.0 + 1e-9);
        assertThat(c.csf()).isCloseTo(10.0 * c.isf() / c.gramsPerUnit(), within(1e-9));
    }

    @Test
    void capsDownwardsToo() {
        TwinConversion.Converted c = TwinConversion.convert(2.0, 2.0, 0.5, 1.6, 0.2);

        assertThat(c.isf()).isCloseTo(1.6, within(1e-9));
        assertThat(c.gramsPerUnit()).isCloseTo(8.0, within(1e-9));
        assertThat(c.csf()).isCloseTo(2.0, within(1e-9));
    }

    @Test
    void noCsfGivesIsfOnly() {
        TwinConversion.Converted c = TwinConversion.convert(2.0, null, 1.1, 0.9, 0.2);

        assertThat(c.isf()).isCloseTo(2.2, within(1e-9));
        assertThat(c.gramsPerUnit()).isNull();
        assertThat(c.csf()).isNull();
    }
}
