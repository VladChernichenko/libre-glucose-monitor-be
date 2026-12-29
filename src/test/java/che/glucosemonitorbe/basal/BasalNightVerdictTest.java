package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightVerdict.Point;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BasalNightVerdictTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 1, 23, 0);

    /** One reading every 15 minutes, crossing midnight. */
    private static List<Point> series(double... mmol) {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < mmol.length; i++) {
            points.add(new Point(START.plusMinutes(15L * i), mmol[i]));
        }
        return points;
    }

    private static Verdict verdict(double... mmol) {
        return BasalNightVerdict.of(series(mmol));
    }

    @Test
    void withinBandIsFlat() {
        assertThat(verdict(6.0, 6.8, 7.5, 7.0)).isEqualTo(Verdict.FLAT);
    }

    @Test
    void exactlyOnTheBandIsFlat() {
        assertThat(verdict(6.0, 7.7)).isEqualTo(Verdict.FLAT);
    }

    @Test
    void endHigherThan1_7IsRising() {
        assertThat(verdict(6.0, 7.0, 7.8)).isEqualTo(Verdict.RISING);
    }

    @Test
    void endLowerIsFalling() {
        assertThat(verdict(8.0, 7.0, 6.2)).isEqualTo(Verdict.FALLING);
    }

    @Test
    void dipBelow3_9IsFallingEvenIfItEndsHigh() {
        assertThat(verdict(6.0, 3.8, 6.0, 9.0)).isEqualTo(Verdict.FALLING);
    }

    @Test
    void exactly3_9IsNotLow() {
        assertThat(verdict(4.5, 3.9, 4.5)).isEqualTo(Verdict.FLAT);
    }

    @Test
    void humpOverBandWithSameEndsIsUnusable() {
        assertThat(verdict(6.0, 9.0, 6.0)).isEqualTo(Verdict.UNUSABLE);
    }

    @Test
    void gapOver20MinIsUnusable() {
        assertThat(BasalNightVerdict.of(List.of(new Point(START, 6.0), new Point(START.plusMinutes(21), 6.0))))
                .isEqualTo(Verdict.UNUSABLE);
    }

    @Test
    void lowWinsOverGap() {
        assertThat(BasalNightVerdict.of(List.of(new Point(START, 3.5), new Point(START.plusHours(3), 9.0))))
                .isEqualTo(Verdict.FALLING);
    }

    @Test
    void tooFewReadingsAreUnusable() {
        assertThat(verdict()).isEqualTo(Verdict.UNUSABLE);
        assertThat(verdict(6.0)).isEqualTo(Verdict.UNUSABLE);
    }

    @Test
    void readingsAreOrderedByTime() {
        List<Point> reversed = series(6.0, 7.0, 8.0).reversed();
        assertThat(BasalNightVerdict.of(reversed)).isEqualTo(Verdict.RISING);
    }
}
