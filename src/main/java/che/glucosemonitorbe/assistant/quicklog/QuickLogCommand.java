package che.glucosemonitorbe.assistant.quicklog;

import java.time.LocalDateTime;

/**
 * A parsed quick-log shorthand. {@code at} is the user's local wall time; {@code glucose} [mmol/L] is set
 * only for a {@link Kind#GLUCOSE} (a glucometer value).
 */
public record QuickLogCommand(Kind kind, Double units, Double carbs, LocalDateTime at, Double glucose) {

    public QuickLogCommand(Kind kind, Double units, Double carbs, LocalDateTime at) {
        this(kind, units, carbs, at, null);
    }

    public enum Kind { RAPID, RAPID_WITH_MEAL, MEAL, FAST_SUGAR, LONG_ACTING, GLUCOSE }
}
