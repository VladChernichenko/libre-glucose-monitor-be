package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.backtest.EngineComparison.Outcome;
import che.glucosemonitorbe.backtest.EngineComparison.Verdict;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** The scoring and the pass rule of {@link EngineComparison}, on hand-made traces. */
class EngineComparisonTest {

    private static final long MIN = 60_000L;
    private static final long BLOCK = 6 * 60 * MIN;

    @Test
    void interpolatesBetweenReadingsAndRefusesLongGaps() {
        EngineComparison.Cgm cgm = new EngineComparison.Cgm(new long[]{0, 10 * MIN, 70 * MIN}, new double[]{5, 7, 9});
        assertThat(cgm.at(5 * MIN)).isCloseTo(6.0, within(1e-9));
        assertThat(cgm.at(10 * MIN)).isEqualTo(7.0);
        assertThat(cgm.at(40 * MIN)).as("60 min gap").isNull();
        assertThat(cgm.at(-1)).isNull();
        assertThat(cgm.at(71 * MIN)).isNull();
    }

    @Test
    void passesWhenEmpiricalIsAsAccurateAndCatchesTheLows() {
        double[] actual = trace(60, 4);
        EngineComparison c = run(actual, k -> actual[k] + 1.0, k -> actual[k]);
        Verdict v = c.verdict();
        assertThat(v.outcome()).as(String.join("\n", v.lines())).isEqualTo(Outcome.PASS);
        assertThat(c.actualLows).isEqualTo(4);
        assertThat(c.empirical.lowsCaught).isEqualTo(4);
        assertThat(c.hovorka.lowsMissed).isEqualTo(4);
        assertThat(c.empirical.mae(60)).isCloseTo(0.0, within(1e-9));
        assertThat(c.hovorka.mae(120)).isCloseTo(1.0, within(1e-9));
        assertThat(c.hovorka.bias(120)).isCloseTo(1.0, within(1e-9));
        assertThat(c.pairedDifference(60, 200, 1L)[0]).isCloseTo(1.0, within(1e-9));
    }

    @Test
    void failsWhenEmpiricalErrorIsMoreThanTheMarginWorse() {
        double[] actual = trace(60, 4);
        EngineComparison c = run(actual, k -> actual[k], k -> actual[k] + 0.11);
        assertThat(c.verdict().outcome()).isEqualTo(Outcome.FAIL);
        // Within the margin: still fine.
        EngineComparison ok = run(actual, k -> actual[k], k -> actual[k] + 0.1);
        assertThat(ok.verdict().outcome()).isEqualTo(Outcome.PASS);
    }

    @Test
    void failsOnASingleExtraMissedLow() {
        double[] actual = trace(60, 4);
        // Empirical identical except it reads the first low as 4.0.
        int firstLow = firstIndexBelow(actual, EngineComparison.LOW_MMOL);
        EngineComparison c = run(actual, k -> actual[k], k -> k == firstLow ? 4.0 : actual[k]);
        Verdict v = c.verdict();
        assertThat(v.outcome()).isEqualTo(Outcome.FAIL);
        assertThat(c.empirical.lowsMissed).isEqualTo(1);
        assertThat(c.hovorka.lowsMissed).isZero();
    }

    @Test
    void allowsAFewFalseLowsButNotMore() {
        // 100 anchors, so three wrong points stay inside the error margin and only rule 4 decides.
        double[] actual = trace(100, 4);
        EngineComparison two = run(actual, k -> actual[k], k -> k < 2 ? 3.5 : actual[k]);
        assertThat(two.empirical.falseLows).isEqualTo(2);
        assertThat(two.verdict().outcome()).isEqualTo(Outcome.PASS);
        EngineComparison three = run(actual, k -> actual[k], k -> k < 3 ? 3.5 : actual[k]);
        Verdict v = three.verdict();
        assertThat(v.outcome()).isEqualTo(Outcome.FAIL);
        assertThat(v.lines()).anyMatch(l -> l.startsWith("Rule 4 FAIL"))
                .noneMatch(l -> l.startsWith("Rule 2 FAIL"));
    }

    @Test
    void isInconclusiveWithTooFewAnchorsOrTooFewLows() {
        double[] few = trace(20, 4);
        assertThat(run(few, k -> few[k], k -> few[k]).verdict().outcome()).isEqualTo(Outcome.INCONCLUSIVE);
        double[] noLows = trace(60, 0);
        Verdict v = run(noLows, k -> noLows[k], k -> noLows[k]).verdict();
        assertThat(v.outcome()).isEqualTo(Outcome.INCONCLUSIVE);
        assertThat(v.lines()).anyMatch(l -> l.startsWith("Rules 3-4 UNTESTED"));
    }

    @Test
    void anchorsMissingFromEitherEngineAreLeftOutOfBoth() {
        double[] actual = trace(60, 4);
        EngineComparison c = new EngineComparison("test");
        EngineComparison.Cgm cgm = cgm(actual);
        for (int k = 0; k < actual.length; k++) {
            c.add("d" + k, k * BLOCK, path(actual[k]), k == 0 ? null : path(actual[k]), cgm);
        }
        assertThat(c.hovorka.scored(60)).isEqualTo(59);
        assertThat(c.empirical.scored(60)).isEqualTo(59);
    }

    @Test
    void overallNeedsTheHourlySetToPassAndNeitherToFail() {
        Verdict pass = new Verdict(Outcome.PASS, List.of()), fail = new Verdict(Outcome.FAIL, List.of()),
                open = new Verdict(Outcome.INCONCLUSIVE, List.of());
        assertThat(EngineComparison.overall(pass, pass)).isEqualTo(Outcome.PASS);
        assertThat(EngineComparison.overall(pass, open)).isEqualTo(Outcome.PASS);
        assertThat(EngineComparison.overall(open, pass)).isEqualTo(Outcome.INCONCLUSIVE);
        assertThat(EngineComparison.overall(pass, fail)).isEqualTo(Outcome.FAIL);
        assertThat(EngineComparison.overall(fail, open)).isEqualTo(Outcome.FAIL);
    }

    // -- helpers -------------------------------------------------------------------------------

    private interface Value {
        double at(int anchor);
    }

    /** One CGM value per anchor, held flat for that anchor's 6 h block; {@code lows} of them at 3.5. */
    private static double[] trace(int anchors, int lows) {
        double[] v = new double[anchors];
        for (int k = 0; k < anchors; k++) v[k] = 6.0 + (k % 5) * 0.5;
        for (int k = 0; k < lows; k++) v[anchors - 1 - k * 3] = 3.5;
        return v;
    }

    private static EngineComparison run(double[] actual, Value hovorka, Value empirical) {
        EngineComparison c = new EngineComparison("test");
        EngineComparison.Cgm cgm = cgm(actual);
        for (int k = 0; k < actual.length; k++) {
            c.add("d" + (k / 4), k * BLOCK, path(hovorka.at(k)), path(empirical.at(k)), cgm);
        }
        return c;
    }

    private static EngineComparison.Cgm cgm(double[] perAnchor) {
        int perBlock = (int) (BLOCK / (5 * MIN));
        long[] ms = new long[perAnchor.length * perBlock];
        double[] mmol = new double[ms.length];
        for (int k = 0; k < perAnchor.length; k++) {
            for (int j = 0; j < perBlock; j++) {
                ms[k * perBlock + j] = k * BLOCK + j * 5 * MIN;
                mmol[k * perBlock + j] = perAnchor[k];
            }
        }
        return new EngineComparison.Cgm(ms, mmol);
    }

    private static Double[] path(double value) {
        Double[] p = new Double[49];
        Arrays.fill(p, value);
        return p;
    }

    private static int firstIndexBelow(double[] v, double line) {
        for (int i = 0; i < v.length; i++) if (v[i] < line) return i;
        throw new IllegalStateException();
    }
}
