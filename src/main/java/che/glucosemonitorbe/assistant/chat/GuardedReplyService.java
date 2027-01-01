package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.ai.LlmGatewayService;
import che.glucosemonitorbe.ai.NumberGuard;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Generates an LLM reply behind the {@link NumberGuard} (spec §6.8). The model's tokens are buffered, never
 * streamed to the client unchecked: the caller sends the returned text only after the guard passed. A reply
 * that fails is regenerated once with the offending numbers named; a second failure (or a blank reply) is
 * replaced by the payload template. {@code confidence} = 1.0 first reply passed, 0.5 the regenerated reply
 * passed, 0.0 template used.
 * Provider failures propagate to the caller. When {@code clientGone} reports a closed stream before a
 * generation (first or regenerate), no LLM call is made and {@link ClientGoneException} is thrown.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GuardedReplyService {

    static final double CONFIDENCE_FIRST = 1.0;
    static final double CONFIDENCE_REGENERATED = 0.5;
    static final double CONFIDENCE_TEMPLATE = 0.0;

    private final LlmGatewayService llm;

    public record Result(String text, String modelId, long latencyMs, double confidence) {}

    /** The client closed the stream before an LLM call; nothing more will be sent. */
    public static final class ClientGoneException extends RuntimeException {
        ClientGoneException() {
            super("Assistant client gone before the LLM call");
        }
    }

    /**
     * @param promptFor builds the prompt; its argument is the offending numbers of the previous try (empty first)
     * @param template  the plain reply built from {@code facts}, used after two failed tries
     * @param clientGone true once the reply stream is known to be closed
     */
    public Result reply(UUID userId, FactsPayload facts, Function<List<String>, String> promptFor,
                        Supplier<String> template, String language, BooleanSupplier clientGone) {
        return reply(userId, facts, promptFor, template, language, clientGone, false);
    }

    /**
     * @param planExplanation true for the explanation of a plan card: also rejects "no (new) dose" wording
     *                        under a card that carries a dose ({@link NumberGuard#checkPlanExplanation})
     */
    public Result reply(UUID userId, FactsPayload facts, Function<List<String>, String> promptFor,
                        Supplier<String> template, String language, BooleanSupplier clientGone,
                        boolean planExplanation) {
        java.util.function.BiFunction<String, FactsPayload, NumberGuard.GuardResult> guard = planExplanation
                ? NumberGuard::checkPlanExplanation : NumberGuard::check;
        long start = System.currentTimeMillis();
        if (clientGone.getAsBoolean()) throw new ClientGoneException();
        Attempt first = generate(promptFor.apply(List.of()), language);
        String modelId = first.modelId;
        String text;
        double confidence;
        NumberGuard.GuardResult g = guard.apply(first.text, facts);
        if (!first.text.isBlank() && g.ok()) {
            text = first.text;
            confidence = CONFIDENCE_FIRST;
        } else {
            log.info("Assistant reply failed the number guard for userId={}, offending={}; regenerating",
                    userId, g.offending());
            if (clientGone.getAsBoolean()) throw new ClientGoneException();
            Attempt second = generate(promptFor.apply(g.offending()), language);
            if (second.modelId != null) modelId = second.modelId;
            NumberGuard.GuardResult g2 = guard.apply(second.text, facts);
            if (!second.text.isBlank() && g2.ok()) {
                text = second.text;
                confidence = CONFIDENCE_REGENERATED;
            } else {
                log.warn("Assistant reply failed the number guard twice for userId={}, offending={}; using template",
                        userId, g2.offending());
                text = template.get();
                confidence = CONFIDENCE_TEMPLATE;
            }
        }
        long latency = System.currentTimeMillis() - start;
        return new Result(text, modelId, latency, confidence);
    }

    private record Attempt(String text, String modelId) {}

    private static final java.util.regex.Pattern REFERENCE_MARKER =
            java.util.regex.Pattern.compile("\\s*\\[\\d{1,2}(?:\\s*,\\s*\\d{1,2})*]");

    /** Replies carry no references (2026-11-27): a stray "[1]" or "[1, 2]" the model still writes is dropped. */
    static String withoutReferenceMarkers(String text) {
        return REFERENCE_MARKER.matcher(text).replaceAll("");
    }

    private Attempt generate(String prompt, String language) {
        StringBuilder buffer = new StringBuilder();
        LlmGatewayService.GatewayResult r = llm.streamPromptReply(prompt, language, buffer::append);
        String text = buffer.length() > 0 ? buffer.toString()
                : (r != null && r.getRawOutput() != null ? r.getRawOutput() : "");
        // Capped before the guard, so the guard checks exactly the text that is sent.
        return new Attempt(ReplyLength.cap(withoutReferenceMarkers(text)), r == null ? null : r.getModelId());
    }
}
