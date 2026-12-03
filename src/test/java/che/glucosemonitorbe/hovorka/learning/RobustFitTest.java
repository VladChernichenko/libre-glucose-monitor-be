package che.glucosemonitorbe.hovorka.learning;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RobustFitTest {

    /** n samples that all carry the same error (predicted - actual). */
    private static List<AnchorSample> samples(int n, double error) {
        List<AnchorSample> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new AnchorSample(60, 8.0 + error, 8.0, 8.0, Regime.FASTING, i % 24));
        }
        return out;
    }

    @Test void pullsTowardTheTruthWithASmallPriorPull() {   // error = 2·(p − 1.3) on 40 samples
        RobustFit fit = new RobustFit(new RobustFit.Config(0.3, 4, 1.345, 4));
        double[] p = fit.fit(q -> samples(40, 2 * (q[0] - 1.3)), new double[]{1.0}, new double[]{0.5}, new double[]{2.0}, null);
        assertThat(p[0]).isBetween(1.2, 1.3);
    }

    @Test void respectsBounds() {
        RobustFit fit = new RobustFit(new RobustFit.Config(0.3, 4, 1.345, 4));
        assertThat(fit.fit(q -> samples(40, 2 * (q[0] - 3.0)), new double[]{1.0}, new double[]{0.5}, new double[]{2.0}, null)[0])
                .isLessThanOrEqualTo(2.0);
    }
}
