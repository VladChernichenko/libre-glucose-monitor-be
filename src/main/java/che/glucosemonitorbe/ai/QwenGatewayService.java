package che.glucosemonitorbe.ai;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.List;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class QwenGatewayService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT  = Duration.ofSeconds(90);

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    private final ObjectMapper objectMapper;

    @Value("${app.ai.qwen.enabled:false}")
    private boolean qwenEnabled;

    @Value("${app.ai.qwen.url:https://dashscope.aliyuncs.com/compatible-mode/v1}")
    private String qwenBaseUrl;

    @Value("${app.ai.qwen.model:qwen-plus}")
    private String qwenModel;

    @Value("${app.ai.qwen.vision-model:qwen-vl-max}")
    private String qwenVisionModel;

    @Value("${app.ai.qwen.label-model:gpt-5.4}")
    private String qwenLabelModel;

    @Value("${app.ai.qwen.api-key:}")
    private String qwenApiKey;

    @PostConstruct
    void logStartup() {
        log.info("[Qwen] enabled={} apiKeySet={} model={} visionModel={} labelModel={}",
                qwenEnabled, qwenApiKey != null && !qwenApiKey.isBlank(), qwenModel, qwenVisionModel, qwenLabelModel);
    }

    public boolean isAvailable() {
        return qwenEnabled && qwenApiKey != null && !qwenApiKey.isBlank();
    }

    /**
     * Stream markdown from Qwen (DashScope OpenAI-compatible API).
     * Returns accumulated content + token usage.
     */
    public LlmGatewayService.GatewayResult streamMarkdown(
            String prompt,
            String modelHint,
            Consumer<String> tokenConsumer
    ) throws Exception {
        long start = System.currentTimeMillis();
        String model = resolveModel(modelHint);
        String payload = buildChatPayload(prompt, model, true);

        log.info("[Qwen] REQUEST model={} url={}/chat/completions promptChars={}",
                model, qwenBaseUrl, prompt.length());
        log.debug("[Qwen] PROMPT:\n{}", prompt);

        HttpResponse<java.io.InputStream> response = sendRequest(payload);
        log.info("[Qwen] RESPONSE httpStatus={}", response.statusCode());
        StringBuilder fullContent = new StringBuilder();
        Integer promptTokens = null;
        Integer completionTokens = null;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                if (!line.startsWith("data: ")) continue;
                String data = line.substring(6).trim();
                if ("[DONE]".equals(data)) break;

                JsonNode chunk = objectMapper.readTree(data);

                JsonNode usageNode = chunk.get("usage");
                if (usageNode != null && !usageNode.isNull()) {
                    promptTokens = usageNode.has("prompt_tokens") ? usageNode.get("prompt_tokens").asInt() : null;
                    completionTokens = usageNode.has("completion_tokens") ? usageNode.get("completion_tokens").asInt() : null;
                }

                JsonNode choices = chunk.get("choices");
                if (choices != null && choices.isArray() && !choices.isEmpty()) {
                    JsonNode delta = choices.get(0).get("delta");
                    if (delta != null && delta.has("content")) {
                        String token = delta.get("content").asText("");
                        if (!token.isEmpty()) {
                            fullContent.append(token);
                            if (tokenConsumer != null) tokenConsumer.accept(token);
                        }
                    }
                }
            }
        }

        // No part of the reply at INFO: it echoes the user's glucose, doses and notes.
        log.info("[Qwen] DONE model={} promptTokens={} completionTokens={} latencyMs={} responseChars={}",
                model, promptTokens, completionTokens, System.currentTimeMillis() - start, fullContent.length());
        log.debug("[Qwen] FULL RESPONSE:\n{}", fullContent);

        return LlmGatewayService.GatewayResult.builder()
                .modelId("qwen:" + model)
                .rawOutput(fullContent.toString())
                .promptTokens(promptTokens)
                .completionTokens(completionTokens)
                .contextWindow(128000)
                .latencyMs(System.currentTimeMillis() - start)
                .build();
    }

    /** One non-streaming chat completion; returns the message content (untrusted text). */
    public String completeSync(String prompt) throws Exception {
        String payload = buildChatPayload(prompt, qwenModel, false);
        log.info("[Qwen] SYNC REQUEST model={} promptChars={}", qwenModel, prompt.length());
        JsonNode root = objectMapper.readTree(sendRequestSync(payload).body());
        JsonNode choices = root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            throw new RuntimeException("Qwen returned no choices");
        }
        return choices.get(0).path("message").path("content").asText("");
    }

    /**
     * Analyze a base64-encoded image with qwen-vl (vision model).
     * Returns the model's text response (expected JSON nutrition data).
     */
    public String analyzeImageSync(String base64Image, String mimeType, String prompt) throws Exception {
        return analyzeImagesSync(List.of("data:" + mimeType + ";base64," + base64Image), prompt);
    }

    /** One vision request with every image ({@code data:} URLs) ahead of the prompt, in order. */
    public String analyzeImagesSync(List<String> imageDataUrls, String prompt) throws Exception {
        return vision(imageDataUrls, prompt, qwenVisionModel, null);
    }

    /** Small print: the label model, with the image kept large. */
    public String analyzeLabelSync(List<String> imageDataUrls, String prompt) throws Exception {
        return vision(imageDataUrls, prompt, qwenLabelModel, "high");
    }

    private String vision(List<String> imageDataUrls, String prompt, String model, String detail) throws Exception {
        ArrayNode parts = objectMapper.createArrayNode();
        for (String url : imageDataUrls) {
            com.fasterxml.jackson.databind.node.ObjectNode image = objectMapper.createObjectNode().put("url", url);
            if (detail != null) image.put("detail", detail);
            parts.add(objectMapper.createObjectNode()
                    .put("type", "image_url")
                    .set("image_url", image));
        }
        parts.add(objectMapper.createObjectNode().put("type", "text").put("text", prompt));

        String payload = objectMapper.createObjectNode()
                .put("model", model)
                .put("stream", false)
                .set("messages", objectMapper.createArrayNode()
                        .add(objectMapper.createObjectNode()
                                .put("role", "user")
                                .set("content", parts)))
                .toString();

        log.info("[QwenVision] REQUEST model={} url={}/chat/completions images={}",
                model, qwenBaseUrl, imageDataUrls.size());
        HttpResponse<String> response = sendRequestSync(payload);
        log.info("[QwenVision] RESPONSE httpStatus={} bodyChars={}", response.statusCode(), response.body().length());
        log.debug("[QwenVision] RESPONSE BODY:\n{}", response.body());
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode choices = root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            throw new RuntimeException("Qwen vision returned no choices");
        }
        String content = choices.get(0).path("message").path("content").asText("{}");
        log.info("[QwenVision] CONTENT chars={}", content.length());
        log.debug("[QwenVision] CONTENT:\n{}", content);
        return content;
    }

    private HttpResponse<java.io.InputStream> sendRequest(String payload) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(qwenBaseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + qwenApiKey)
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        // Stream the body: buffering as a String waits for the full completion and burns the
        // MVC async budget after vision already used most of it (client then times out with no Done).
        HttpResponse<java.io.InputStream> response =
                HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() >= 400) {
            String errBody;
            try (java.io.InputStream in = response.body()) {
                errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            log.error("[Qwen] HTTP error status={} code={}", response.statusCode(), providerErrorCode(errBody));
            log.debug("[Qwen] HTTP error body:\n{}", errBody);
            throw new RuntimeException("Qwen API error status=" + response.statusCode());
        }
        return response;
    }

    private HttpResponse<String> sendRequestSync(String payload) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(qwenBaseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + qwenApiKey)
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            log.error("[QwenVision] HTTP error status={} code={}", response.statusCode(),
                    providerErrorCode(response.body()));
            log.debug("[QwenVision] HTTP error body:\n{}", response.body());
            // The body can quote the request, so it stays out of the message callers log.
            throw new RuntimeException("Qwen API error status=" + response.statusCode());
        }
        return response;
    }

    private String buildChatPayload(String prompt, String model, boolean stream) throws Exception {
        var node = objectMapper.createObjectNode()
                .put("model", model)
                .put("stream", stream);
        if (stream) {
            node.set("stream_options", objectMapper.createObjectNode().put("include_usage", true));
        }
        node.set("messages", objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode()
                        .put("role", "user")
                        .put("content", prompt)));
        return node.toString();
    }

    private String resolveModel(String hint) {
        if (hint != null && !hint.isBlank() && isQwenModelName(hint)) {
            return hint.trim();
        }
        return qwenModel;
    }

    private boolean isQwenModelName(String name) {
        return name.startsWith("qwen") || name.startsWith("qwen-");
    }

    /**
     * The provider's error code ({@code error.code}, else {@code error.type}, else top-level
     * {@code code}) for the log line; never the message, which can quote the prompt.
     */
    String providerErrorCode(String body) {
        if (body == null || body.isBlank()) return "none";
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode error = root.path("error");
            for (JsonNode n : new JsonNode[]{error.path("code"), error.path("type"), root.path("code")}) {
                if (n.isValueNode() && !n.asText().isBlank()) {
                    String code = n.asText();
                    return code.length() > 64 ? code.substring(0, 64) : code;
                }
            }
            return "unknown";
        } catch (Exception e) {
            return "unparsed";
        }
    }
}
