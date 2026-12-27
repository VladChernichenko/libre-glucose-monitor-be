package che.glucosemonitorbe.assistant.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

/**
 * Prompts that hand the LLM a {@link FactsPayload}, and the plain templates used when a reply fails the
 * number guard twice. Templates print payload numbers rounded to one decimal, so they always pass the guard.
 */
final class AssistantPrompts {

    private static final ObjectMapper JSON = new ObjectMapper();

    private AssistantPrompts() {}

    static String question(FactsPayload facts, String question, List<String> offending) {
        return "You are a personal type 1 diabetes assistant chatting with the user. "
                + "Reply in " + languageName(facts.language())
                + ", the language of the user's message, even though the facts are in English. "
                + "Use 35 to " + ReplyLength.MAX_WORDS + " words, plain text. Lead with the single most important "
                + "fact for the question (usually a number); skip generic advice such as 'monitor closely'. "
                + "For a general 'how am I doing' question, give only the current glucose, IOB/COB and the "
                + "forecast from 'state' (forecastIn2h, forecastLowest4h, forecastHighest4h); do not mention "
                + "past or planned meals unless the user asks about them. "
                + "'forecastAccuracy' (if present) is how often the twin's forecast was right: 'percent' of "
                + "the +1 h/+2 h checks over the last 'windowDays' days. When 'percent' is missing there are too "
                + "few checks to judge ('checks' of the 'minChecks' needed): say the twin is still learning and "
                + "its accuracy is not known yet, never call the forecast reliable or accurate, and give no "
                + "forecast numbers (no peak, landing or value in 2 h): the app does not know the user well "
                + "enough yet to forecast them. Otherwise, "
                + "whenever you give a forecast number, add how reliable it is, e.g. 'twin hit 43% of checks', "
                + "and below 60% call it a rough guide. "
                + "Quote numbers, times and dates ONLY from the facts JSON below (converting mmol/L to mg/dL is "
                + "allowed); never invent, estimate or recompute numbers. 'citations' are clinical passages for "
                + "background only: never cite them, name their sources, or write reference markers like [1] or "
                + "links, and never quote a number from them. "
                + "Never issue imperative dosing commands; give cautious decision-support wording. "
                + "You cannot add, change or remove notes, doses or settings: never say you did. If the user "
                + "asks to remove an entry, tell them to write e.g. 'remove the 1 U' to get a Remove button, "
                + "or to delete it in the Notes tab. A turn that begins with 'Logged note' is an entry the user "
                + "saved (insulin, carbs, or both); count it. A turn that begins with 'Deleted note' means the user "
                + "already removed that entry; treat it as gone and do not count its carbs, insulin or glucose. "
                + "'state' is now; 'episodes' are the user's own past events with their outcomes "
                + "(minutes are counted from 'at'); refer to them when they help answer. "
                + "'plan' (if present) is the meal plan card shown earlier in this chat: 'doseUnits' is the "
                + "model's dose. 'history' (if present) is that card's history dose: 'historyUnits' comes from "
                + "the similar past meals in 'history.episodes' - for each, the insulin per gram it implies "
                + "(the dose taken, adjusted for where glucose landed at +4 h and for any low), the median of "
                + "those times this meal's carbs, plus today's correction minus IOB, rounded to 0.5 U. Use it "
                + "to explain why the two doses differ; neither is preferred. "
                + retry(offending)
                + "\nFacts JSON:\n" + json(facts)
                + "\nUser message:\n" + question;
    }

    static String plan(FactsPayload facts, List<String> offending) {
        return "You explain a meal plan to a person with type 1 diabetes. Reply in " + languageName(facts.language())
                + " in at most " + ReplyLength.MAX_WORDS + " words, most important first, plain text. Use ONLY the numbers in the facts JSON below; "
                + "never invent or recompute numbers. Never issue imperative dosing commands; describe what the "
                + "model suggests. 'doseUnits' (if present) is the insulin the card suggests taking now, on top "
                + "of any insulin on board: always mention it, and never say no dose or no new dose is suggested "
                + "when it is present. 'pauseMinutes' and 'pauseReason' are only about how long to wait before "
                + "eating; no pause never means no dose. 'proteinCarbsDosed' (if present) is the carb-equivalent "
                + "of the meal's protein that the dose and forecast already cover for its late rise. "
                + "If fat or protein is high, say the rise may come late. "
                + "If the calculator refused or there is no fresh CGM reading, say so plainly; FORECAST_LOW means "
                + "the dose was withheld because with it the forecast falls to 'forecastLowest', below 'lowThreshold'. "
                + "'episodes' are the user's similar past meals with their outcomes; you may compare with them. "
                + "'forecastAccuracy' (if present) is how often the twin's forecast was right: 'percent' of "
                + "the +1 h/+2 h checks over the last 'windowDays' days. When 'percent' is missing there are too "
                + "few checks to judge ('checks' of the 'minChecks' needed): say the twin is still learning and "
                + "its accuracy is not known yet, never call the forecast reliable or accurate, and give no "
                + "forecast numbers (no peak, landing or value in 2 h): the app does not know the user well "
                + "enough yet to forecast them. Otherwise, "
                + "whenever you give a forecast number, add how reliable it is, e.g. 'twin hit 43% of checks', "
                + "and below 60% call it a rough guide. "
                + retry(offending)
                + "\nFacts JSON:\n" + json(facts);
    }

    static String questionTemplate(FactsPayload f) {
        boolean ru = "ru".equals(f.language());
        FactsPayload.State s = f.state() == null ? FactsPayload.State.builder().build() : f.state();
        StringBuilder sb = new StringBuilder();
        if (s.glucose() != null) {
            sb.append(ru ? "Сейчас: глюкоза " : "Right now: glucose ").append(fmt(s.glucose()))
                    .append(ru ? " ммоль/л" : " mmol/L");
            if (s.glucoseAt() != null) sb.append(ru ? " в " : " at ").append(s.glucoseAt());
            sb.append(", ");
        } else {
            sb.append(ru ? "Свежих данных CGM сейчас нет. " : "No fresh CGM reading right now. ");
        }
        sb.append("IOB ").append(fmt(s.iob())).append(ru ? " ЕД" : " U")
                .append(", COB ").append(fmt(s.cob())).append(ru ? " г." : " g.");
        if (f.episodes() != null && !f.episodes().isEmpty()) {
            sb.append(ru ? " Похожие эпизоды из вашей истории показаны выше." : " Similar past episodes are shown above.");
        }
        FactsPayload.HistoryFacts h = f.history();
        if (h != null && h.historyUnits() != null && h.modelUnits() != null && h.episodeCount() != null) {
            sb.append(ru ? " Доза модели " : " The model's dose was ").append(fmt(h.modelUnits()))
                    .append(ru ? " ЕД; доза по истории " : " U; the history dose ").append(fmt(h.historyUnits()))
                    .append(ru ? " ЕД получена из " : " U comes from ").append(h.episodeCount())
                    .append(ru ? " похожих прошлых приёмов пищи." : " similar past meals.");
        }
        sb.append(ru ? " Надёжно ответить по вашим данным не получилось; проверьте детали в приложении."
                : " I could not answer this reliably from your data; please check the details in the app.");
        return sb.toString();
    }

    static String planTemplate(FactsPayload f) {
        boolean ru = "ru".equals(f.language());
        FactsPayload.PlanFacts p = f.plan();
        if (p == null) return questionTemplate(f);
        String carbs = portion(p, ru);
        if (Boolean.TRUE.equals(p.noFreshCgmReading())) {
            return (ru ? "Свежих данных CGM нет, поэтому доза и пауза не предлагаются."
                    : "No fresh CGM reading, so no dose or pause is suggested.") + carbs;
        }
        if ("FORECAST_LOW".equals(p.calculatorRefused()) && p.forecastLowest() != null && p.lowThreshold() != null) {
            return (ru ? "Доза не предлагается: с ней прогноз опускается до " : "No dose suggested: with it the forecast drops to ")
                    + fmt(p.forecastLowest()) + (ru ? " ммоль/л, ниже " : " mmol/L, below ") + fmt(p.lowThreshold())
                    + (ru ? ". Сначала поешьте или купируйте, затем спросите снова." : ". Eat or treat first, then ask again.")
                    + carbs;
        }
        if ("FORECAST_UNRELIABLE".equals(p.calculatorRefused())) {
            return (ru ? "\u0414\u043e\u0437\u0443 \u043d\u0435 \u043f\u0440\u0435\u0434\u043b\u0430\u0433\u0430\u044e: \u043f\u0440\u043e\u0433\u043d\u043e\u0437 \u043f\u043e\u043a\u0430 \u043d\u0435\u043d\u0430\u0434\u0451\u0436\u0435\u043d, \u043f\u0440\u0438\u043b\u043e\u0436\u0435\u043d\u0438\u0435 \u0435\u0449\u0451 \u043e\u0431\u0443\u0447\u0430\u0435\u0442\u0441\u044f."
                    : "No dose suggested: the forecast isn't reliable yet, the app is still learning.") + carbs;
        }
        if (p.calculatorRefused() != null) {
            return (ru ? "Калькулятор не предложил дозу (" : "The calculator did not suggest a dose (")
                    + p.calculatorRefused() + ")." + carbs;
        }
        StringBuilder sb = new StringBuilder(ru ? "Модель предлагает " : "The model suggests ")
                .append(fmt(p.doseUnits())).append(ru ? " ЕД" : " U");
        if (p.forecastPeak() != null && p.forecastLowest() != null) {
            sb.append(ru ? "; прогноз: пик " : "; forecast peak ").append(fmt(p.forecastPeak()))
                    .append(ru ? ", минимум " : ", lowest ").append(fmt(p.forecastLowest()))
                    .append(ru ? " ммоль/л" : " mmol/L");
        }
        return sb.append('.').append(carbs).toString();
    }


    /** Total portion weight first, then the nutrient split. */
    private static String portion(FactsPayload.PlanFacts p, boolean ru) {
        String nutrients = (ru ? "\u0423\u0433\u043b\u0435\u0432\u043e\u0434\u044b " : "Carbs ") + fmt(p.carbs())
                + (ru ? " \u0433, \u0436\u0438\u0440 " : " g, fat ") + fmt(p.fat())
                + (ru ? " \u0433, \u0431\u0435\u043b\u043e\u043a " : " g, protein ") + fmt(p.protein())
                + (ru ? " \u0433, \u043a\u043b\u0435\u0442\u0447\u0430\u0442\u043a\u0430 " : " g, fiber ") + fmt(p.fiber())
                + (ru ? " \u0433." : " g.");
        if (p.massG() == null) return " " + nutrients;
        return (ru ? " \u041c\u0430\u0441\u0441\u0430 " : " ") + fmt(p.massG()) + (ru ? " \u0433. " : " g total. ") + nutrients;
    }

    private static String retry(List<String> offending) {
        if (offending == null || offending.isEmpty()) return "";
        return "Your previous answer used numbers or dosing commands not in the facts: " + String.join(", ", offending)
                + ". Answer again without them, using only numbers from the facts and never telling the user "
                + "to take, inject or add insulin. ";
    }

    static String json(FactsPayload facts) {
        try {
            return JSON.writeValueAsString(facts);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise the facts payload", e);
        }
    }

    private static String languageName(String language) {
        return "ru".equals(language) ? "Russian" : "English";
    }

    static String fmt(Double v) {
        if (v == null || !Double.isFinite(v)) return "?";
        double r = Math.round(v * 10.0) / 10.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
}
