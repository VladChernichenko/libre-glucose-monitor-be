package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The dawn window, where the empirical twin's flat-basal assumption costs the most.
 *
 * <p>Basal need is highest between midnight and 10:00, and the twin assumes basal holds glucose
 * flat, so a fasting overnight forecast reads flat through exactly those hours. The window is the
 * model's; the size of the rise is the user's, because diurnal insulin action does not extrapolate
 * from a population - so {@code driftDawn} is 0 until it has been fitted, and these tests cover the
 * mechanism rather than any particular rise.</p>
 */
class EmpiricalTwinDawnTest {

    private static final double START_MMOL = 7.0;
    /** A rise of this many mg/dL per hour, standing in for whatever a user's own fit produces. */
    private static final double A_RISE = 6;

    private static final EmpiricalTwinParams NO_DAWN = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams WITH_DAWN =
            EmpiricalTwinParams.defaults().withDriftDawn(A_RISE);

    /**
     * The model's clock: local wall time placed on a UTC clock, the same way
     * {@code EmpiricalEventMapper.epochMs} does it, so the hour read off it is the local hour.
     */
    private static long atLocal(int hour, int minute) {
        return LocalDateTime.of(2026, 12, 25, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    private static List<EmpiricalTwinEngine.Point> fasting(long anchor, EmpiricalTwinParams params) {
        return EmpiricalTwinEngine.forecast(anchor, List.of(new Reading(anchor, START_MMOL)),
                List.of(), params, EmpiricalTwinEngine.HORIZON_MIN);
    }

    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.get(minute / EmpiricalTwinEngine.STEP_MIN).mmol();
    }

    @Test
    @DisplayName("no dawn rise by default - the reference forecast is untouched")
    void noDawnRiseByDefault() {
        assertThat(NO_DAWN.driftDawn()).isZero();
        assertThat(fasting(atLocal(3, 0), NO_DAWN))
                .as("3 a.m. fasting, still a flat line without a fitted rise")
                .isEqualTo(fasting(atLocal(3, 0), EmpiricalTwinParams.defaults()));
        assertThat(at(fasting(atLocal(3, 0), NO_DAWN), 240)).isEqualTo(START_MMOL, within(1e-9));
    }

    @Test
    @DisplayName("a fitted rise lifts a fasting night and stops at 10 a.m.")
    void aFittedRiseLiftsAFastingNight() {
        // 03:00 to 07:00 is four hours, all of it inside the window.
        assertThat(at(fasting(atLocal(3, 0), WITH_DAWN), 240) - START_MMOL)
                .as("four hours of the rise")
                .isEqualTo(A_RISE * 4 / EmpiricalTwinEngine.MGDL_PER_MMOL, within(1e-9));

        // 08:00 to 12:00 crosses the end of the window, so only the first two hours count.
        assertThat(at(fasting(atLocal(8, 0), WITH_DAWN), 240) - START_MMOL)
                .as("the window closes at 10 a.m. part way through")
                .isEqualTo(A_RISE * 2 / EmpiricalTwinEngine.MGDL_PER_MMOL, within(1e-9));
    }

    @Test
    @DisplayName("an afternoon forecast is untouched - that is the low-need half of the day")
    void anAfternoonForecastIsUntouched() {
        assertThat(fasting(atLocal(13, 0), WITH_DAWN))
                .isEqualTo(fasting(atLocal(13, 0), NO_DAWN));
    }

    @Test
    @DisplayName("the window runs from midnight to 10, and wraps the clock cleanly")
    void theWindowRunsFromMidnightToTen() {
        assertThat(EmpiricalTwinEngine.DAWN_START_H).isZero();
        assertThat(EmpiricalTwinEngine.DAWN_END_H).isEqualTo(10);

        assertThat(EmpiricalTwinEngine.dawnFactor(minutesAt(0, 0))).as("midnight is in").isEqualTo(1);
        assertThat(EmpiricalTwinEngine.dawnFactor(minutesAt(9, 59))).as("09:59 is in").isEqualTo(1);
        assertThat(EmpiricalTwinEngine.dawnFactor(minutesAt(10, 0))).as("10:00 is out").isZero();
        assertThat(EmpiricalTwinEngine.dawnFactor(minutesAt(23, 59))).as("just before midnight is out")
                .isZero();
        assertThat(EmpiricalTwinEngine.dawnFactor(-30))
                .as("30 min before the epoch is 23:30, so the clock wraps instead of going negative")
                .isZero();
        assertThat(EmpiricalTwinEngine.dawnFactor(-23 * 60))
                .as("23 hours before the epoch is 01:00, which is in the window")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a negative rise is allowed - the reverse-dawn hours fall rather than rise")
    void aNegativeRiseIsAllowed() {
        assertThat(NO_DAWN.withDriftDawn(-A_RISE).driftDawn()).isEqualTo(-A_RISE);
        assertThat(at(fasting(atLocal(3, 0), NO_DAWN.withDriftDawn(-A_RISE)), 240))
                .isLessThan(START_MMOL);
        assertThat(WITH_DAWN.withDriftDawn(Double.NaN))
                .as("an unusable value keeps the one in force").isEqualTo(WITH_DAWN);
    }

    private static double minutesAt(int hour, int minute) {
        return atLocal(hour, minute) / 60_000.0;
    }
}
