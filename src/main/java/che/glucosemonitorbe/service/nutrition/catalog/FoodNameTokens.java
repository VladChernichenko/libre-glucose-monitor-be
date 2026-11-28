package che.glucosemonitorbe.service.nutrition.catalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared food-name tokenizer: lowercase words of at least three letters. */
public final class FoodNameTokens {

    private static final Pattern WORD = Pattern.compile("[\\p{L}]{3,}");
    private static final Set<String> PREP_WORDS = Set.of(
            "raw", "cooked", "boiled", "fresh", "fried", "baked", "steamed", "grilled", "roasted",
            "with", "and", "without");

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\u0085\\u2028\\u2029]");

    private FoodNameTokens() {}

    /** User text made safe for a log line: CR, LF and other control characters become spaces. */
    public static String loggable(String text) {
        return text == null ? null : CONTROL.matcher(text).replaceAll(" ");
    }

    public static List<String> tokens(String name, boolean dropPrepWords) {
        List<String> out = new ArrayList<>();
        if (name == null) return out;
        Matcher m = WORD.matcher(name.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String t = m.group();
            if (dropPrepWords && PREP_WORDS.contains(t)) continue;
            out.add(t);
        }
        return out;
    }
}
