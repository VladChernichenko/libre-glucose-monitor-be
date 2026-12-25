package che.glucosemonitorbe.hovorka;

import che.glucosemonitorbe.domain.ActivityIntensity;
import che.glucosemonitorbe.entity.Note;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link ActivityProvider} backed by a user's logged activity notes. For a time {@code t}, {@code a(t)}
 * is the maximum mapped intensity of any logged activity whose window
 * {@code [start, start + duration_min]} contains {@code t}, clamped to {@code [0,1]}; 0 when no activity
 * covers {@code t}. An optional per-user activity gain scales each window's intensity (default 1.0).
 *
 * <p>When there are no usable activity notes the factory returns {@link ActivityProvider#NONE}, so the
 * model behaves exactly as it does with no activity (the "no activity ⇒ bit-identical" invariant).</p>
 */
public final class NotesActivityProvider implements ActivityProvider {

    private record Window(long startMs, long endMs, double level) {}

    private final List<Window> windows;
    private final double gain;
    private final boolean latePhase;

    private NotesActivityProvider(List<Window> windows, double gain, boolean latePhase) {
        this.windows = windows;
        this.gain = gain;
        this.latePhase = latePhase;
    }

    /** Build from activity notes with the population gain (1.0). */
    public static ActivityProvider fromNotes(List<Note> notes) {
        return fromNotes(notes, 1.0);
    }

    /**
     * As {@link #fromNotes(List)}, also reporting the late post-exercise phase from
     * {@link #lateIntensityAt}. Live forecasts only: a calibration replay or the event detector
     * uses {@link #fromNotes}, so the twin keeps being fitted to the model without it.
     */
    public static ActivityProvider fromNotesWithLatePhase(List<Note> notes) {
        ActivityProvider p = fromNotes(notes, 1.0);
        return p instanceof NotesActivityProvider n
                ? new NotesActivityProvider(n.windows, n.gain, true)
                : p;
    }

    /**
     * Build from activity notes, scaling each window's intensity by {@code gain} (a per-user activity
     * response multiplier). Returns {@link ActivityProvider#NONE} when there are no usable activity notes.
     */
    public static ActivityProvider fromNotes(List<Note> notes, double gain) {
        if (notes == null) return ActivityProvider.NONE;
        List<Window> windows = new ArrayList<>();
        for (Note n : notes) {
            if (n == null || !n.isActivity() || n.getTimestamp() == null
                    || n.getDurationMin() == null || n.getDurationMin() <= 0) {
                continue;
            }
            ActivityIntensity level = ActivityIntensity.fromName(n.getIntensity());
            if (level == null) continue;
            long start = n.getTimestamp().toInstant(ZoneOffset.UTC).toEpochMilli();
            long end = start + n.getDurationMin() * 60_000L;
            windows.add(new Window(start, end, level.aLevel()));
        }
        if (windows.isEmpty()) return ActivityProvider.NONE;
        return new NotesActivityProvider(windows, gain, false);
    }

    @Override
    public double intensityAt(LocalDateTime time) {
        long t = time.toInstant(ZoneOffset.UTC).toEpochMilli();
        double max = 0.0;
        for (Window w : windows) {
            if (t >= w.startMs() && t < w.endMs() && w.level() > max) {
                max = w.level();
            }
        }
        return ActivityModulation.clampIntensity(max * gain);
    }

    /**
     * The late phase of any session that ended between {@link ActivityModulation#LATE_END_MIN} and
     * {@link ActivityModulation#LATE_START_MIN} minutes before {@code time}, at its own intensity
     * scaled by session length over {@link ActivityModulation#LATE_REFERENCE_MIN} (capped at
     * {@link ActivityModulation#LATE_MAX_SCALE}), so a short session carries less of it than the
     * 45-minute one the studies measured. Read off the logged windows rather than a reservoir, so
     * nothing has to be warm-started 11 h before the forecast. Always 0 unless this provider was
     * built by {@link #fromNotesWithLatePhase}.
     */
    @Override
    public double lateIntensityAt(LocalDateTime time) {
        if (!latePhase) return 0.0;
        long t = time.toInstant(ZoneOffset.UTC).toEpochMilli();
        double max = 0.0;
        for (Window w : windows) {
            double sinceEndMin = (t - w.endMs()) / 60_000.0;
            if (sinceEndMin < ActivityModulation.LATE_START_MIN
                    || sinceEndMin > ActivityModulation.LATE_END_MIN) {
                continue;
            }
            double durationMin = Math.max(0, w.endMs() - w.startMs()) / 60_000.0;
            double scale = Math.min(ActivityModulation.LATE_MAX_SCALE,
                    durationMin / ActivityModulation.LATE_REFERENCE_MIN);
            max = Math.max(max, w.level() * scale);
        }
        return ActivityModulation.clampIntensity(max * gain);
    }
}
