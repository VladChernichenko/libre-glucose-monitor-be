package che.glucosemonitorbe.coefficients;

import static che.glucosemonitorbe.coefficients.Verdict.*;
import static org.assertj.core.api.Assertions.assertThat;

import che.glucosemonitorbe.coefficients.VerificationVerdict.Pair;
import che.glucosemonitorbe.coefficients.VerificationVerdict.Result;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class VerificationVerdictTest {

    private static final double ACTUAL = 6.0;

    /** A pair whose forecasts miss the actual value by the given errors at both horizons. */
    private static Pair pair(double oldError, double newError) {
        return new Pair(ACTUAL + oldError, ACTUAL + newError, ACTUAL,
                ACTUAL + oldError, ACTUAL + newError, ACTUAL);
    }

    private static List<Pair> times(int n, Pair p) {
        return new ArrayList<>(Collections.nCopies(n, p));
    }

    private static List<Pair> mix(int n, Pair a, int m, Pair b) {
        List<Pair> all = times(n, a);
        all.addAll(times(m, b));
        return all;
    }

    @Test
    void sevenPairsIsNotEnough() {
        Result r = VerificationVerdict.of(times(7, pair(0.5, 2.0)));
        assertThat(r.verdict()).isEqualTo(NOT_ENOUGH_DATA);
        assertThat(r.pairs()).isEqualTo(7);
    }

    @Test
    void eightPairsIsEnoughAndErrorsAreMeans() {
        Result r = VerificationVerdict.of(times(8, pair(0.5, 2.0)));
        assertThat(r.verdict()).isEqualTo(WORSE);
        assertThat(r.pairs()).isEqualTo(8);
        assertThat(r.errorOld()).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(r.errorNew()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void worseNeedsBothMarginAndTwoThirds() {
        // new mean error is 0.6 larger, but the old forecast is closer in only 4 of 9
        List<Pair> pairs = mix(4, pair(0.5, 2.3), 5, pair(1.5, 1.26));
        Result r = VerificationVerdict.of(pairs);
        assertThat(r.errorNew() - r.errorOld()).isCloseTo(0.6667, org.assertj.core.data.Offset.offset(1e-3));
        assertThat(r.verdict()).isEqualTo(SAME);
    }

    @Test
    void twoThirdsWithoutMarginIsSame() {
        assertThat(VerificationVerdict.of(times(9, pair(1.0, 1.4))).verdict()).isEqualTo(SAME);
    }

    @Test
    void worseAtHalfMmolAndSixOfNine() {
        // mean difference: (6 * 0.75 + 3 * 0.0) / 9 = 0.5, old closer in exactly 6 of 9
        List<Pair> pairs = mix(6, pair(1.0, 1.75), 3, new Pair(7.0, 5.0, ACTUAL, 7.0, 5.0, ACTUAL));
        assertThat(VerificationVerdict.of(pairs).verdict()).isEqualTo(WORSE);
    }

    @Test
    void betterIsTheMirror() {
        List<Pair> pairs = mix(6, pair(1.75, 1.0), 3, new Pair(7.0, 5.0, ACTUAL, 7.0, 5.0, ACTUAL));
        assertThat(VerificationVerdict.of(pairs).verdict()).isEqualTo(BETTER);
    }

    @Test
    void exactlyHalfMmolSurvivesFloatingPointError() {
        // 1.7 - 1.2 is 0.49999999999999994 in doubles
        Pair p = new Pair(1.2, 1.7, 0.0, 1.2, 1.7, 0.0);
        assertThat(VerificationVerdict.of(times(8, p)).verdict()).isEqualTo(WORSE);
        Pair mirrored = new Pair(1.7, 1.2, 0.0, 1.7, 1.2, 0.0);
        assertThat(VerificationVerdict.of(times(8, mirrored)).verdict()).isEqualTo(BETTER);
    }

    @Test
    void justBelowHalfMmolIsSame() {
        assertThat(VerificationVerdict.of(times(8, pair(1.0, 1.49))).verdict()).isEqualTo(SAME);
    }

    @Test
    void equallyCloseForecastsDoNotCountForEitherSide() {
        // old strictly closer in 5 of 9; the other 4 are ties (forecasts on both sides of the actual)
        Pair tie = new Pair(7.0, 5.0, ACTUAL, 7.0, 5.0, ACTUAL);
        assertThat(VerificationVerdict.of(mix(5, pair(1.0, 3.0), 4, tie)).verdict()).isEqualTo(SAME);
    }

    @Test
    void pairsThatDifferBelowPointTwoAreDropped() {
        List<Pair> pairs = mix(7, pair(0.5, 2.0), 3, pair(1.0, 1.19));
        Result r = VerificationVerdict.of(pairs);
        assertThat(r.pairs()).isEqualTo(7);
        assertThat(r.verdict()).isEqualTo(NOT_ENOUGH_DATA);
    }

    @Test
    void differenceOfExactlyPointTwoIsKept() {
        // 1.2 - 1.0 is 0.19999999999999996 in doubles
        Pair p = new Pair(1.0, 1.2, 1.0, 1.0, 1.2, 1.0);
        assertThat(VerificationVerdict.of(times(8, p)).pairs()).isEqualTo(8);
    }

    @Test
    void differenceAtOneHorizonKeepsThePair() {
        Pair p = new Pair(6.0, 6.0, ACTUAL, 6.0, 7.0, ACTUAL);
        assertThat(VerificationVerdict.of(times(8, p)).pairs()).isEqualTo(8);
    }

    @Test
    void pairWithoutAnyActualIsDropped() {
        Pair p = new Pair(5.0, 7.0, null, 5.0, 7.0, null);
        Result r = VerificationVerdict.of(times(8, p));
        assertThat(r.pairs()).isZero();
        assertThat(r.verdict()).isEqualTo(NOT_ENOUGH_DATA);
        assertThat(r.errorOld()).isZero();
        assertThat(r.errorNew()).isZero();
    }

    @Test
    void pairWithOnly60ActualCounts() {
        Pair p = new Pair(6.5, 8.0, ACTUAL, 6.0, 20.0, null);
        Result r = VerificationVerdict.of(times(8, p));
        assertThat(r.pairs()).isEqualTo(8);
        assertThat(r.errorOld()).isEqualTo(0.5);
        assertThat(r.errorNew()).isEqualTo(2.0);
    }

    @Test
    void horizonWithAMissingForecastIsNotUsed() {
        Pair p = new Pair(6.5, 8.0, ACTUAL, null, 20.0, ACTUAL);
        Result r = VerificationVerdict.of(times(8, p));
        assertThat(r.pairs()).isEqualTo(8);
        assertThat(r.errorOld()).isEqualTo(0.5);
        assertThat(r.errorNew()).isEqualTo(2.0);
    }

    @Test
    void betterNeedsTwoThirds() {
        // new mean error is 0.67 smaller, but the new forecast is closer in only 4 of 9
        List<Pair> pairs = mix(4, pair(2.3, 0.5), 5, pair(1.26, 1.5));
        assertThat(VerificationVerdict.of(pairs).verdict()).isEqualTo(SAME);
    }

    @Test
    void betterNeedsTheMargin() {
        assertThat(VerificationVerdict.of(times(9, pair(1.4, 1.0))).verdict()).isEqualTo(SAME);
    }

    @Test
    void errorIsAveragedOverBothHorizons() {
        Result r = VerificationVerdict.of(times(8, new Pair(6.5, 8.0, 6.0, 7.5, 9.0, 6.0)));
        assertThat(r.errorOld()).isEqualTo(1.0);
        assertThat(r.errorNew()).isEqualTo(2.5);
    }

    @Test
    void pairWithOnly120ActualCounts() {
        Result r = VerificationVerdict.of(times(8, new Pair(5.0, 9.0, null, 6.5, 8.0, 6.0)));
        assertThat(r.pairs()).isEqualTo(8);
        assertThat(r.errorOld()).isEqualTo(0.5);
        assertThat(r.errorNew()).isEqualTo(2.0);
    }

    @Test
    void differenceOnlyWhereThereIsNoActualDropsThePair() {
        Result r = VerificationVerdict.of(times(8, new Pair(6.5, 6.5, 6.0, 5.0, 9.0, null)));
        assertThat(r.pairs()).isZero();
        assertThat(r.verdict()).isEqualTo(NOT_ENOUGH_DATA);
    }

    @Test
    void nullsNeverThrow() {
        Pair empty = new Pair(null, null, null, null, null, null);
        assertThat(VerificationVerdict.of(Arrays.asList(empty, null)).pairs()).isZero();
        assertThat(VerificationVerdict.of(null).verdict()).isEqualTo(NOT_ENOUGH_DATA);
    }
}
