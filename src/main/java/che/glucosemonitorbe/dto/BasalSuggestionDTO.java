package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDate;
import java.util.List;

/**
 * Advice on the long-acting insulin dose, from the user's last clean nights.
 *
 * @param show          whether the app shows the card now; false in stage COEFFICIENTS and for 3 days
 *                      after an accept or dismiss
 * @param stage         BASAL while the long-acting dose comes first, else COEFFICIENTS
 * @param cleanNights   0-3: how many of the latest clean nights in a row agree. Once the 3 days after an
 *                      answer to a dose advice are over, only nights after those it was based on count,
 *                      here and in {@code verdict} and {@code nights}; {@code stage} still weighs them all
 * @param blockers      why nights among the last three did not count: late_meal_or_dose, activity,
 *                      sensor_gap, sick, no_basal_dose; empty once three agree
 * @param verdict       FLAT, RISING or FALLING once three nights agree; else null
 * @param currentUnits  the dose the last counted night ran on; null without one, or when another
 *                      long-acting dose was logged within 6 h of it, so its size is unclear
 * @param proposedUnits the dose to try; null when there is none to propose. With a RISING or FALLING
 *                      verdict that means: hidden for 3 days after an answer ({@code show} is false),
 *                      the dose is unclear ({@code currentUnits} is null), a low in the last 14 nights
 *                      rules an increase out (RISING), or the dose is already 1 U (FALLING)
 * @param nights        the latest clean nights, newest first, at most three
 */
public record BasalSuggestionDTO(boolean show, String stage, int cleanNights, List<String> blockers,
                                 String verdict, Double currentUnits, Integer proposedUnits, List<Night> nights) {

    /** @param date the evening the night began on */
    public record Night(@JsonFormat(pattern = "yyyy-MM-dd") LocalDate date, String verdict,
                        double startMmol, double endMmol, double hours) {}
}
