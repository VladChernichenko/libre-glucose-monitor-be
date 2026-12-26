package che.glucosemonitorbe.assistant.chat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.Builder;

/**
 * Everything the LLM may say numbers about (spec §6.8), serialised as JSON into the prompt and used by
 * {@link che.glucosemonitorbe.ai.NumberGuard} as the whitelist. Glucose in mmol/L, insulin in units, carbs
 * in grams, times as the user's wall clock ({@code HH:mm} or {@code yyyy-MM-ddTHH:mm}). Never the full
 * history: the current state, the plan (if any), up to a few episodes, banner, citations, last turns.
 */
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FactsPayload(String language, String now, State state, ForecastAccuracy forecastAccuracy,
                           PlanFacts plan, HistoryFacts history,
                           List<EpisodeFacts> episodes, BannerFacts banner, List<CitationFacts> citations,
                           List<TurnFacts> turns) {

    /**
     * Too few of the user's forecasts are checked to know how well the app forecasts them:
     * {@code forecastAccuracy} is present with no percent.
     */
    public boolean learning() {
        return forecastAccuracy != null && forecastAccuracy.percent() == null;
    }

    /**
     * These facts with no forecast numbers while {@link #learning()}: the app doesn't know the user well
     * enough to forecast them yet. The lowest point stays only where it explains a dose withheld for a
     * low (the calculator's refusal), which is a low warning rather than a forecast to plan around.
     */
    public FactsPayload withoutForecastWhileLearning() {
        if (!learning()) return this;
        State s = state == null ? null
                : state.toBuilder().forecastIn2h(null).forecastLowest4h(null).forecastHighest4h(null).build();
        PlanFacts p = plan == null ? null : plan.toBuilder()
                .forecastPeak(null)
                .forecastLowest(plan.calculatorRefused() != null ? plan.forecastLowest() : null)
                .forecastHours(plan.calculatorRefused() != null ? plan.forecastHours() : null)
                .build();
        return new FactsPayload(language, now, s, forecastAccuracy, p, history, episodes, banner, citations, turns);
    }

    /**
     * How often the digital twin's forecast has been right (the "Twin N%" pill): {@code hits} of
     * {@code checks} +1 h/+2 h forecast checks within 2 mmol/L-ish tolerance over the last
     * {@code windowDays} days, as a rounded {@code percent}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    /** {@code percent} is null while fewer than {@code minChecks} checks are scored: too few to judge. */
    public record ForecastAccuracy(Integer percent, Integer hits, Integer checks, Integer windowDays, Integer minChecks) {
        public ForecastAccuracy(Integer percent, Integer hits, Integer checks, Integer windowDays) {
            this(percent, hits, checks, windowDays, che.glucosemonitorbe.assistant.snapshot.HitRateService.MIN_CHECKS);
        }
    }

    /**
     * Current state on the assistant clock. {@code glucose} is null without a fresh CGM reading; the
     * forecast fields (dashboard forecast: value near +2 h, lowest and highest over 4 h) are null too.
     */
    @Builder(toBuilder = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record State(Double glucose, String glucoseAt, Double iob, Double cob,
                        Double forecastIn2h, Double forecastLowest4h, Double forecastHighest4h) {}

    /** The meal plan being explained; dose/pause fields are null when stale or refused. */
    @Builder(toBuilder = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanFacts(String meal, Double carbs, Double carbsLow, Double carbsHigh, Double fat, Double protein,
                            Double fiber, Double massG, Double gi, String pattern, Boolean noFreshCgmReading,
                            String calculatorRefused, Double doseUnits, Integer pauseMinutes, Double forecastPeak,
                            Double forecastLowest, String pauseReason, Integer forecastHours,
                            Double lowThreshold, Double proteinCarbsDosed) {}

    /**
     * A past episode with its outcome; also the wire shape of one card in the {@code episodes} event.
     * {@code kind} is MEAL, CORRECTION, ACTIVITY or LOW; {@code id} is the meal_episode, note or hypo_event
     * id; minutes are relative to {@code at}; {@code score} (meals only) is the similarity in [0,1].
     */
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EpisodeFacts(String id, String kind, String at, String text, Double carbs, Double fat,
                               Double protein, Double doseUnits, Integer pauseMinutes, Double startGlucose,
                               Double peak, Integer peakMinute, Double nadir, Integer nadirMinute, Double g60,
                               Double g120, Double g240, Integer minutesBelow39, Integer minutesAbove10,
                               Integer activityMinutes, Boolean contaminated, Double score) {}

    /**
     * The history-dose banner of {@link #plan} (spec §6.6): the dose the user's similar past meals imply,
     * the aggregates the banner line shows, and the qualifying episodes behind it.
     */
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HistoryFacts(Double modelUnits, Double historyUnits, Double deltaPct, Integer episodeCount,
                               Double typicalDoseUnits, Double peakLow, Double peakHigh, Double landing,
                               String pendingIsfNote, List<EpisodeFacts> episodes) {}

    public record BannerFacts(String level, String text) {}

    /**
     * A retrieved clinical passage (spec §6.9). {@code ref} is its citation id: the reply cites it as
     * {@code [ref]}, and numbers from this passage (excerpt, title, year, citation) are quotable only in a
     * sentence carrying that marker, never as an insulin dose. The GENERAL disclaimer has no {@code ref}
     * (background only, not citable). {@code id} is the clinical_knowledge_chunk id
     * (trace); {@code url} goes to the citation chip only, not to the LLM.
     */
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CitationFacts(String id, Integer ref, String title, String source, Integer year,
                                @JsonIgnore String url, String citation, String excerpt) {}

    public record TurnFacts(String role, String text) {}
}
