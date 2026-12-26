package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.assistant.common.ContextTag;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.entity.Note;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * Maps the app's event model onto the empirical twin's event types (the table in
 * {@code specs/empirical-twin-port.md}).
 *
 * <p>App timestamps are the user's local wall time. The model only needs intervals between events
 * and the clock hour of a meal, so wall time is placed on a UTC clock by {@link #epochMs} and the
 * hour is read off the wall time itself.</p>
 */
public final class EmpiricalEventMapper {

    private EmpiricalEventMapper() {}

    /**
     * A carb entry: a rescue carb (hypo treatment) is fast sugar, anything else a meal. GI, the
     * fatty / fruit flags and the weight of fat pass through; absent ones stay null, the model's
     * neutral value.
     */
    public static EmpiricalEvent carbs(CarbsEntry entry) {
        EmpiricalEvent.Type type = RescueCarbProfile.isRescue(entry.getAbsorptionMode())
                ? EmpiricalEvent.Type.FAST : EmpiricalEvent.Type.MEAL;
        return new EmpiricalEvent(type, epochMs(entry.getTimestamp()), null,
                entry.getCarbs() != null ? entry.getCarbs() : 0.0, localHour(entry.getTimestamp()),
                entry.getFattyMeal(), entry.getFruit(), entry.getEstimatedGi(), entry.getFat());
    }

    /** A rapid-acting dose. */
    public static EmpiricalEvent insulin(InsulinDose dose) {
        return new EmpiricalEvent(EmpiricalEvent.Type.INSULIN, epochMs(dose.getTimestamp()), null,
                dose.getUnits() != null ? dose.getUnits() : 0.0, localHour(dose.getTimestamp()),
                null, null, null);
    }

    /**
     * An activity note with a duration, as a walk from its timestamp to timestamp + duration; empty
     * for any other note. The model has one activity term, fitted on walks, so every logged activity
     * maps to it whatever its type or intensity.
     */
    public static Optional<EmpiricalEvent> walk(Note note) {
        if (!note.isActivity() || note.getTimestamp() == null
                || note.getDurationMin() == null || note.getDurationMin() <= 0) {
            return Optional.empty();
        }
        long start = epochMs(note.getTimestamp());
        return Optional.of(new EmpiricalEvent(EmpiricalEvent.Type.WALK, start,
                start + note.getDurationMin() * 60_000L, 0.0, localHour(note.getTimestamp()),
                null, null, null));
    }

    /**
     * A note tagged {@link ContextTag#ALCOHOL} as one drink; empty for any other note.
     *
     * <p>The tag records that there was a drink, not how many, and the model's alcohol term is per
     * drink. One per tagged note is what the app's owner chose: it under-states an evening of
     * several, and the forecast is correspondingly gentler than the evening was. The tag is stored
     * as a JSON array of names, matched here on the name alone so a malformed array cannot throw
     * inside a forecast.</p>
     */
    public static Optional<EmpiricalEvent> alcohol(Note note) {
        if (note == null || note.getTimestamp() == null || !hasAlcoholTag(note.getContextTags())) {
            return Optional.empty();
        }
        return Optional.of(new EmpiricalEvent(EmpiricalEvent.Type.ALCOHOL, epochMs(note.getTimestamp()),
                null, DRINKS_PER_TAGGED_NOTE, localHour(note.getTimestamp()), null, null, null));
    }

    /** Drinks a single tagged note stands for. */
    public static final double DRINKS_PER_TAGGED_NOTE = 1;

    /**
     * Whether a stored {@code contextTags} array names {@link ContextTag#ALCOHOL}. Matched as a
     * quoted name, so {@code ["ALCOHOL"]} counts and a longer name that merely contains it would
     * not.
     */
    private static boolean hasAlcoholTag(String contextTags) {
        return contextTags != null && contextTags.contains("\"" + ContextTag.ALCOHOL.name() + "\"");
    }

    /** Local wall time on a UTC clock. */
    public static long epochMs(LocalDateTime wallTime) {
        return wallTime.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    private static double localHour(LocalDateTime wallTime) {
        return wallTime.getHour() + wallTime.getMinute() / 60.0;
    }
}
