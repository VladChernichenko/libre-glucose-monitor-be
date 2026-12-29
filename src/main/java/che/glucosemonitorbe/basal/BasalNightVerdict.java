package che.glucosemonitorbe.basal;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

/** What one stretch of sensor data says about the long-acting dose. Sensor only, no model. */
public final class BasalNightVerdict {

    public enum Verdict { FLAT, RISING, FALLING, UNUSABLE }

    /** A sensor reading at the user's local wall time, the clock notes are stored on. */
    public record Point(LocalDateTime at, double mmol) {}

    static final double LOW_MMOL = 3.9;
    static final Duration MAX_GAP = Duration.ofMinutes(20);
    /** How far end may sit from start, and max from min, for the night to be flat. */
    private static final double BAND_MMOL = 1.7;
    /** 7.7 - 6.0 is a hair over 1.7 in doubles. */
    private static final double EPS = 1e-9;

    private BasalNightVerdict() {}

    public static Verdict of(List<Point> cgm) {
        // First: a low is a reason to take less, however patchy the rest of the night is.
        if (cgm.stream().anyMatch(p -> p.mmol() < LOW_MMOL)) return Verdict.FALLING;
        if (cgm.size() < 2) return Verdict.UNUSABLE;
        List<Point> points = cgm.stream().sorted(Comparator.comparing(Point::at)).toList();
        double min = points.getFirst().mmol();
        double max = min;
        for (int i = 1; i < points.size(); i++) {
            if (gapBetween(points.get(i - 1), points.get(i))) return Verdict.UNUSABLE;
            min = Math.min(min, points.get(i).mmol());
            max = Math.max(max, points.get(i).mmol());
        }
        double change = points.getLast().mmol() - points.getFirst().mmol();
        if (change > BAND_MMOL + EPS) return Verdict.RISING;
        if (change < -BAND_MMOL - EPS) return Verdict.FALLING;
        return max - min > BAND_MMOL + EPS ? Verdict.UNUSABLE : Verdict.FLAT;
    }

    static boolean gapBetween(Point earlier, Point later) {
        return Duration.between(earlier.at(), later.at()).compareTo(MAX_GAP) > 0;
    }
}
