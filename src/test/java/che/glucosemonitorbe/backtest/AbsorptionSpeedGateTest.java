package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.backtest.AbsorptionSpeedGate.GateRow;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AbsorptionSpeedGateTest {

    private static GateRow row(double m60Off, double m60On, double m120Off, double m120On, double[] allOff, double[] allOn) {
        return new GateRow("c", m60Off, m60On, m120Off, m120On, allOff, allOn, 0, 0);
    }

    private static double[] all(double v) {
        return new double[] {v, v, v, v};
    }

    @Test
    void equalErrorsAreNotWorse() {
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, 1.0, 2.0, 2.0, all(1.5), all(1.5)))).isTrue();
    }

    @Test
    void aNaNOnEitherSideIsNeverNotWorse() {   // B4: a missing score must not pass the gate
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, Double.NaN, 2.0, 2.0, all(1.5), all(1.5)))).isFalse();
        assertThat(AbsorptionSpeedGate.notWorse(row(Double.NaN, 1.0, 2.0, 2.0, all(1.5), all(1.5)))).isFalse();
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, 1.0, Double.NaN, 2.0, all(1.5), all(1.5)))).isFalse();
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, 1.0, 2.0, Double.NaN, all(1.5), all(1.5)))).isFalse();
        double[] nanAt2 = {1.5, 1.5, Double.NaN, 1.5};
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, 1.0, 2.0, 2.0, all(1.5), nanAt2))).isFalse();
        assertThat(AbsorptionSpeedGate.notWorse(row(1.0, 1.0, 2.0, 2.0, nanAt2, all(1.5)))).isFalse();
    }
}
