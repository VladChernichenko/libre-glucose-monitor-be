package che.glucosemonitorbe.sick;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The floor that caps how much extra insulin illness can ask for.
 *
 * <p>SEVERE's 0.50 means each unit does half as much, a doubling of insulin need, and
 * SEVERE_UNRESPONSIVE's 0.40 implies +150%. Sick-day guidance works in supplemental correction
 * doses of roughly 5-20% of total daily dose per step, and the model review found no study
 * supporting a fixed doubling. The floor lets that ceiling be lowered without editing the levels,
 * and it is 0 by default, because raising it lowers the insulin an ill user is advised to take.</p>
 */
class SickSeverityFloorTest {

    @AfterEach
    void resetFloor() {
        SickSeverity.isfMultiplierFloor = 0;
    }

    @Test
    @DisplayName("no floor by default - every level is exactly as declared")
    void noFloorByDefault() {
        assertThat(SickSeverity.isfMultiplierFloor).isZero();
        for (SickSeverity s : SickSeverity.values()) {
            assertThat(s.isfMultiplier())
                    .as("%s is unchanged", s)
                    .isEqualTo(s.declaredIsfMultiplier());
        }
        assertThat(SickSeverity.SEVERE.isfMultiplier()).isEqualTo(0.50);
        assertThat(SickSeverity.SEVERE_UNRESPONSIVE.isfMultiplier()).isEqualTo(0.40);
    }

    @Test
    @DisplayName("a floor at moderate stops the two severe levels asking for more than moderate does")
    void aFloorAtModerateCapsTheSevereLevels() {
        SickSeverity.isfMultiplierFloor = SickSeverity.MODERATE.declaredIsfMultiplier();

        assertThat(SickSeverity.MILD.isfMultiplier()).as("gentler than the floor, untouched")
                .isEqualTo(0.85);
        assertThat(SickSeverity.MODERATE.isfMultiplier()).isEqualTo(0.70);
        assertThat(SickSeverity.SEVERE.isfMultiplier()).as("0.50 raised to the floor").isEqualTo(0.70);
        assertThat(SickSeverity.SEVERE_UNRESPONSIVE.isfMultiplier()).as("0.40 too").isEqualTo(0.70);

        // 1 / 0.70 is about 1.43x the insulin, against 2x and 2.5x uncapped.
        assertThat(1 / SickSeverity.SEVERE.isfMultiplier()).isEqualTo(1.43, within(0.01));
        assertThat(1 / SickSeverity.SEVERE.declaredIsfMultiplier()).isEqualTo(2.0, within(1e-9));
    }

    @Test
    @DisplayName("the declared value is what the floor is measured against, not the floored one")
    void theDeclaredValueIsUnaffectedByTheFloor() {
        SickSeverity.isfMultiplierFloor = 0.70;

        assertThat(SickSeverity.SEVERE.declaredIsfMultiplier()).isEqualTo(0.50);
        assertThat(SickSeverity.SEVERE_UNRESPONSIVE.declaredIsfMultiplier()).isEqualTo(0.40);
    }

    @Test
    @DisplayName("the floor leaves the basal reference and the step-up ladder alone")
    void theFloorTouchesNothingElse() {
        SickSeverity.isfMultiplierFloor = 0.70;

        assertThat(SickSeverity.SEVERE.basalNeed()).isEqualTo(0.30);
        assertThat(SickSeverity.SEVERE_UNRESPONSIVE.basalNeed()).isEqualTo(0.30);
        assertThat(SickSeverity.SEVERE.next()).contains(SickSeverity.SEVERE_UNRESPONSIVE);
        assertThat(SickSeverity.SEVERE_UNRESPONSIVE.selectable()).isFalse();
    }
}
