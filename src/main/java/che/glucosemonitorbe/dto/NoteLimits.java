package che.glucosemonitorbe.dto;

/**
 * Bounds on what a note may carry through /api/notes (review S2), shared with the chat's quick log
 * ({@code AssistantNoteWriter}) so both ways in accept the same values. Carbs, insulin and glucose
 * feed COB, IOB and the forecast, so an impossible value is refused rather than stored.
 * The text forms exist because bean-validation annotations take the bound as a string.
 */
public final class NoteLimits {

    private NoteLimits() {}

    /** Grams of carbs in one note. */
    public static final double MAX_CARBS_G = 300.0;
    public static final String MAX_CARBS_G_TEXT = "300";

    /** Units of insulin in one note (bolus or basal). */
    public static final double MAX_INSULIN_UNITS = 100.0;
    public static final String MAX_INSULIN_UNITS_TEXT = "100";

    /** The range a glucometer reports, mmol/L. */
    public static final double MIN_GLUCOSE_MMOL = 1.1;
    public static final String MIN_GLUCOSE_MMOL_TEXT = "1.1";
    public static final double MAX_GLUCOSE_MMOL = 33.3;
    public static final String MAX_GLUCOSE_MMOL_TEXT = "33.3";

    /** Minutes of one activity session. */
    public static final int MAX_ACTIVITY_MINUTES = 1440;

    /** Column widths of the notes table (V1__baseline_schema.sql). */
    public static final int MEAL_CHARS = 50;
    public static final int TYPE_CHARS = 20;
    public static final int ABSORPTION_MODE_CHARS = 32;
    public static final int ACTIVITY_TYPE_CHARS = 20;
    public static final int INTENSITY_CHARS = 12;
    public static final int SITE_ZONE_CHARS = 16;

    /** Free text: long enough for any real note, short enough not to fan out into hundreds of food lookups. */
    public static final int COMMENT_CHARS = 1000;
    public static final int DETAILED_INPUT_CHARS = 2000;
    public static final int INSULIN_DOSE_CHARS = 4000;
    public static final int NUTRITION_PROFILE_CHARS = 20000;
}
