package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The delayed second phase after exercise: glucose use from
 * {@link EmpiricalTwinEngine#WALK_LATE_START_H} to {@link EmpiricalTwinEngine#WALK_LATE_END_H} hours
 * after a session ends.
 *
 * <p>The twin's own walk terms fade within 3 h, so a session that ended 8 h ago shapes nothing in
 * the v2.4 model - which is the gap these tests pin down. They also hold the 2-6 h quiet window
 * open: McMahon found requirement back at rest levels there, so the late phase must not bleed into
 * it, and the reference forecast must stay exactly as it was while {@code walkLateDrop} is 0.</p>
 */
class EmpiricalTwinLatePhaseTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 8.0;
    /** The live rate over the 3 h of the late window that falls inside a 4 h forecast [mg/dL]. */
    private static final double THREE_HOUR_DROP_MGDL = EmpiricalTwinParams.LIVE_WALK_LATE_DROP * 3;

    private static final EmpiricalTwinParams LATE_OFF = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams LATE_ON =
            EmpiricalTwinParams.defaults().withWalkLateDrop(EmpiricalTwinParams.LIVE_WALK_LATE_DROP);

    /** One session of {@code durationMin} that ended {@code endedHoursAgo} before the anchor. */
    private static List<EmpiricalEvent> session(double endedHoursAgo, int durationMin) {
        long end = ANCHOR - (long) (endedHoursAgo * 3_600_000L);
        return List.of(new EmpiricalEvent(EmpiricalEvent.Type.WALK, end - durationMin * 60_000L, end,
                0, 12.0, null, null, null));
    }

    private static List<EmpiricalTwinEngine.Point> forecast(List<EmpiricalEvent> events,
                                                            EmpiricalTwinParams params) {
        return EmpiricalTwinEngine.forecast(ANCHOR, List.of(new Reading(ANCHOR, START_MMOL)),
                events, params, EmpiricalTwinEngine.HORIZON_MIN);
    }

    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.get(minute / EmpiricalTwinEngine.STEP_MIN).mmol();
    }

    /** How much lower than the no-late-phase forecast the path sits at {@code minute} [mg/dL]. */
    private static double dropMgdl(List<EmpiricalEvent> events, int minute) {
        return (at(forecast(events, LATE_OFF), minute) - at(forecast(events, LATE_ON), minute))
                * EmpiricalTwinEngine.MGDL_PER_MMOL;
    }

    @Test
    @DisplayName("default params carry no late phase - the v2.4 reference forecast")
    void defaultsCarryNoLatePhase() {
        assertThat(LATE_OFF.walkLateDrop()).isZero();
        assertThat(LATE_ON.walkLateDrop()).isEqualTo(EmpiricalTwinParams.LIVE_WALK_LATE_DROP);
        assertThat(forecast(session(8, 45), LATE_OFF))
                .as("a session 8 h ago shapes nothing in the reference model")
                .isEqualTo(forecast(List.of(), LATE_OFF));
    }

    @Test
    @DisplayName("a session that ended 8 h ago lowers the forecast, then levels off at +11 h")
    void aSessionEightHoursAgoLowersTheForecast() {
        List<EmpiricalEvent> walk = session(8, 45);
        List<EmpiricalTwinEngine.Point> late = forecast(walk, LATE_ON);

        // The window closes 11 h after the session, which is +180 min from this anchor.
        assertThat(dropMgdl(walk, 180)).as("3 h of the window fall inside the 4 h forecast")
                .isEqualTo(THREE_HOUR_DROP_MGDL, within(1e-9));
        assertThat(at(late, 240)).as("past +11 h nothing more is taken")
                .isEqualTo(at(late, 180), within(1e-9));
        assertThat(at(late, 180)).as("the forecast stays physiological").isGreaterThan(1.0);
    }

    @Test
    @DisplayName("the window opens part way through a forecast when the session ended 5 h ago")
    void theWindowOpensPartWayThroughTheForecast() {
        List<EmpiricalEvent> walk = session(5, 45);

        assertThat(dropMgdl(walk, 100)).as("+7 h falls at +120 min, so nothing is taken before it")
                .isZero();
        assertThat(dropMgdl(walk, 240)).as("2 h of the window inside the forecast")
                .isEqualTo(EmpiricalTwinParams.LIVE_WALK_LATE_DROP * 2, within(1e-9));
    }

    @Test
    @DisplayName("the 2 to 6 hour quiet window is left alone")
    void theQuietWindowIsLeftAlone() {
        assertThat(forecast(session(2, 45), LATE_ON))
                .as("a session 2 h ago reaches its late window only after this forecast ends")
                .isEqualTo(forecast(session(2, 45), LATE_OFF));
    }

    @Test
    @DisplayName("session length scales the late phase, and a long session is capped")
    void sessionLengthScalesTheLatePhase() {
        assertThat(dropMgdl(session(8, 20), 180))
                .as("a 20-minute stroll carries 20/45 of the measured session's late phase")
                .isEqualTo(THREE_HOUR_DROP_MGDL * 20 / EmpiricalTwinEngine.WALK_LATE_REFERENCE_MIN,
                        within(1e-9));
        assertThat(dropMgdl(session(8, 180), 180))
                .as("a 3-hour ride stops at twice the studied session, not six times")
                .isEqualTo(THREE_HOUR_DROP_MGDL * EmpiricalTwinEngine.WALK_LATE_MAX_SCALE, within(1e-9));
    }

    @Test
    @DisplayName("the factor is the session-length scale inside the window and 0 outside it")
    void theFactorIsZeroOutsideTheWindow() {
        double anchorMinutes = ANCHOR / 60_000.0;

        assertThat(EmpiricalTwinEngine.lateWalkFactor(anchorMinutes, session(8, 45)))
                .as("8 h after a 45-minute session").isEqualTo(1.0, within(1e-9));
        assertThat(EmpiricalTwinEngine.lateWalkFactor(anchorMinutes, session(2, 45)))
                .as("too soon").isZero();
        assertThat(EmpiricalTwinEngine.lateWalkFactor(anchorMinutes, session(12, 45)))
                .as("the window has closed").isZero();
        assertThat(EmpiricalTwinEngine.lateWalkFactor(anchorMinutes, List.of()))
                .as("no session logged").isZero();
    }
}
