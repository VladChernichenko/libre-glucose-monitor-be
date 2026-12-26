package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Where a drink's effect sits. The v2.4 model spreads it from 2 to 10 h after the drink, fitted on
 * one lager on one evening. Turner et al. found no significant difference in evening or overnight
 * glucose and the whole effect the next morning, so a live forecast moves the window to 11-15 h.
 *
 * <p>These tests hold the reference window exactly where it was - {@code EmpiricalTwinGoldenTest}
 * holds the engine to {@code twin-reference.js} - and pin the live window to the hours the study
 * measured.</p>
 */
class EmpiricalTwinAlcoholTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 8.0;

    private static final EmpiricalTwinParams REFERENCE = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams MORNING = EmpiricalTwinParams.defaults()
            .withAlcoholWindow(EmpiricalTwinParams.LIVE_ALC_DELAY_H, EmpiricalTwinParams.LIVE_ALC_SPREAD_H);
    /** The whole live configuration: the study's window, with the per-drink fall halved. */
    private static final EmpiricalTwinParams LIVE = MORNING
            .withAlcoholScale(EmpiricalTwinParams.LIVE_ALC_SCALE);

    /** One drink taken {@code hoursAgo} before the anchor. */
    private static List<EmpiricalEvent> drink(double hoursAgo) {
        return List.of(new EmpiricalEvent(EmpiricalEvent.Type.ALCOHOL,
                ANCHOR - (long) (hoursAgo * 3_600_000L), null, 1, 21.0, null, null, null));
    }

    private static List<EmpiricalTwinEngine.Point> forecast(List<EmpiricalEvent> events,
                                                            EmpiricalTwinParams params) {
        return EmpiricalTwinEngine.forecast(ANCHOR, List.of(new Reading(ANCHOR, START_MMOL)),
                events, params, EmpiricalTwinEngine.HORIZON_MIN);
    }

    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.get(minute / EmpiricalTwinEngine.STEP_MIN).mmol();
    }

    /** How far the forecast has fallen from the starting value by {@code minute} [mg/dL]. */
    private static double fallMgdl(List<EmpiricalEvent> events, EmpiricalTwinParams params, int minute) {
        return (START_MMOL - at(forecast(events, params), minute)) * EmpiricalTwinEngine.MGDL_PER_MMOL;
    }

    @Test
    @DisplayName("the reference window is still 2 to 10 h after the drink")
    void theReferenceWindowIsUnchanged() {
        assertThat(REFERENCE.alcDelayH()).isEqualTo(2);
        assertThat(REFERENCE.alcSpreadH()).isEqualTo(8);
        // A drink 2 h ago: the window opens at the anchor, so 4 of its 8 h fall in this forecast.
        assertThat(fallMgdl(drink(2), REFERENCE, 240))
                .as("half of the 40 mg/dL drop, over 4 h of an 8 h spread")
                .isEqualTo(REFERENCE.alcDrop() * 4 / 8.0, within(1e-9));
    }

    @Test
    @DisplayName("the live window carries nothing overnight, where the study found no difference")
    void theLiveWindowIsQuietOvernight() {
        assertThat(forecast(drink(2), MORNING))
                .as("2 h after the drink is still 9 h short of the window")
                .isEqualTo(forecast(List.of(), MORNING));
        assertThat(forecast(drink(6), MORNING))
                .as("6 h after, the window opens an hour past the end of this forecast")
                .isEqualTo(forecast(List.of(), MORNING));
        assertThat(fallMgdl(drink(8), MORNING, 180))
                .as("8 h after, the window opens at +3 h, so the first three hours are still flat")
                .isZero();
    }

    @Test
    @DisplayName("the live window opens 11 h after the drink and is spent by 15 h")
    void theLiveWindowSitsWhereTheStudyMeasuredIt() {
        assertThat(MORNING.alcDelayH()).isEqualTo(EmpiricalTwinParams.LIVE_ALC_DELAY_H);
        assertThat(MORNING.alcSpreadH()).isEqualTo(EmpiricalTwinParams.LIVE_ALC_SPREAD_H);

        // A drink 12 h ago: the window opened an hour back and runs to +3 h from here.
        List<EmpiricalEvent> yesterdayEvening = drink(12);
        assertThat(fallMgdl(yesterdayEvening, MORNING, 180))
                .as("3 of the window's 4 h fall inside this forecast")
                .isEqualTo(MORNING.alcDrop() * 3 / 4.0, within(1e-9));
        assertThat(at(forecast(yesterdayEvening, MORNING), 240))
                .as("the drop is spent at +15 h and the forecast is flat after it")
                .isEqualTo(at(forecast(yesterdayEvening, MORNING), 180), within(1e-9));
    }

    @Test
    @DisplayName("the drop scales with the number of drinks")
    void theDropScalesWithDrinks() {
        List<EmpiricalEvent> three = List.of(new EmpiricalEvent(EmpiricalEvent.Type.ALCOHOL,
                ANCHOR - 12 * 3_600_000L, null, 3, 21.0, null, null, null));

        assertThat(fallMgdl(three, MORNING, 180))
                .isEqualTo(3 * fallMgdl(drink(12), MORNING, 180), within(1e-9));
    }

    @Test
    @DisplayName("an unusable delay or spread keeps the window in force")
    void anUnusableWindowIsIgnored() {
        assertThat(MORNING.withAlcoholWindow(Double.NaN, Double.NaN)).isEqualTo(MORNING);
        assertThat(MORNING.withAlcoholWindow(EmpiricalTwinParams.LIVE_ALC_DELAY_H, 0))
                .as("a zero spread would divide the whole drop into one instant")
                .isEqualTo(MORNING);
    }

    @Test
    @DisplayName("the reference keeps the whole fitted fall per drink")
    void theReferenceKeepsTheFittedFall() {
        assertThat(REFERENCE.alcScale())
                .as("1 keeps twin-reference.js the oracle")
                .isEqualTo(1.0);
        assertThat(fallMgdl(drink(12), REFERENCE, 240))
                .as("a drink 12 h ago spent its 2 to 10 h window before the anchor")
                .isEqualTo(0.0, within(1e-9));
        assertThat(fallMgdl(drink(2), REFERENCE, 240))
                .as("and the window's own 4 h inside the forecast still carry half the fitted fall")
                .isEqualTo(REFERENCE.alcDrop() / 2, within(1e-9));
    }

    @Test
    @DisplayName("a live forecast halves every drink's fall, at every point of the window")
    void theLiveFallIsHalvedThroughout() {
        assertThat(EmpiricalTwinParams.LIVE_ALC_SCALE).isEqualTo(0.5);
        for (int minute = 0; minute <= EmpiricalTwinEngine.HORIZON_MIN;
             minute += EmpiricalTwinEngine.STEP_MIN) {
            double full = fallMgdl(drink(11), MORNING, minute);
            double halved = fallMgdl(drink(11), LIVE, minute);
            assertThat(halved)
                    .as("fall at +%d min", minute)
                    .isEqualTo(full / 2, within(1e-9));
        }
    }

    @Test
    @DisplayName("the morning after a drink at 22:30 falls half as far")
    void theMorningAfterFallsHalfAsFar() {
        // 11 h after the drink its window opens, so a 4 h forecast from then covers all of it.
        double full = fallMgdl(drink(11), MORNING, 240);
        double halved = fallMgdl(drink(11), LIVE, 240);

        assertThat(full)
                .as("the whole fitted fall, over the live window's 4 h")
                .isEqualTo(REFERENCE.alcDrop(), within(1e-9));
        assertThat(halved).isEqualTo(REFERENCE.alcDrop() / 2, within(1e-9));
        assertThat(halved - full)
                .as("20 mg/dL less of a fall than before, which is 1.11 mmol/L")
                .isEqualTo(-20.0, within(1e-9));
    }

    @Test
    @DisplayName("an unusable scale keeps the one in force, and two drinks still count twice")
    void anUnusableScaleIsIgnored() {
        assertThat(LIVE.withAlcoholScale(Double.NaN).alcScale()).isEqualTo(0.5);
        assertThat(LIVE.withAlcoholScale(-1).alcScale()).isEqualTo(0.5);
        assertThat(LIVE.withAlcoholScale(0).alcScale()).as("0 switches the term off").isEqualTo(0.0);

        List<EmpiricalEvent> two = List.of(new EmpiricalEvent(EmpiricalEvent.Type.ALCOHOL,
                ANCHOR - 11 * 3_600_000L, null, 2, 21.0, null, null, null));
        assertThat(fallMgdl(two, LIVE, 240))
                .as("two drinks fall twice as far as one, halved")
                .isEqualTo(REFERENCE.alcDrop(), within(1e-9));
    }
}
