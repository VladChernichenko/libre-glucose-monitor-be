package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.dto.json.OffsetSecondsSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * The empirical twin's 4 h forecast from one logged note, beside what the CGM actually did.
 * Times are the user's local wall time with its offset; glucose is mmol/L.
 *
 * <p>The forecast is the snapshot frozen when the note was logged: every 5 min from +5, with
 * lower and upper equal to glucose (no cone) and coverage 0.</p>
 *
 * @param startGlucose CGM value at the anchor; null when there is none, and then no forecast
 * @param forecast     every 5 min from the anchor to +240, with the likely-range cone
 * @param actual       CGM readings from 60 min before the anchor to 240 min after
 * @param markers      doses, carbs, basal and activity in that window
 * @param checks       forecast vs actual at +60, +120 and +240
 * @param pending      the +240 point is still in the future
 * @param learning     too few of the user's forecasts are checked yet to show one: the forecast is
 *                     then empty and the checks carry no forecast value
 * @param scoredChecks the user's meals forecast right so far (the name is kept for the apps); null when unknown
 * @param minChecks    checks needed before forecasts are shown; null when the gate is off
 */
public record AnchorForecastDTO(
        ForecastAnchorDTO anchor,
        Double startGlucose,
        List<Point> forecast,
        List<Reading> actual,
        List<Marker> markers,
        List<Check> checks,
        double coverage,
        boolean pending,
        boolean learning,
        Integer scoredChecks,
        Integer minChecks
) {
    public AnchorForecastDTO(ForecastAnchorDTO anchor, Double startGlucose, List<Point> forecast, List<Reading> actual,
                             List<Marker> markers, List<Check> checks, double coverage, boolean pending) {
        this(anchor, startGlucose, forecast, actual, markers, checks, coverage, pending, false, null, null);
    }

    /** The same history without the forecast: what a user the app is still learning sees. */
    public AnchorForecastDTO learning(int scoredChecks, int minChecks) {
        List<Check> withoutForecast = checks.stream()
                .map(c -> new Check(c.minute(), null, c.actual(), null))
                .toList();
        return new AnchorForecastDTO(anchor, startGlucose, List.of(), actual, markers, withoutForecast, coverage,
                pending, true, scoredChecks, minChecks);
    }

    public record Point(
            int minute,
            @JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime time,
            double glucose,
            double lower,
            double upper
    ) {}

    public record Reading(@JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime time, double glucose) {}

    /** @param kind INSULIN, BASAL, CARBS or ACTIVITY; amount is units, grams or minutes */
    public record Marker(@JsonSerialize(using = OffsetSecondsSerializer.class) OffsetDateTime time, String kind,
                         double amount) {}

    /** @param actual null when the CGM has no value there yet (or a gap); hit then null too */
    public record Check(int minute, Double forecast, Double actual, Boolean hit) {}
}
