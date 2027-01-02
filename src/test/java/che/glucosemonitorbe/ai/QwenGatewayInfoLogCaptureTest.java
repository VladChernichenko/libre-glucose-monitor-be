package che.glucosemonitorbe.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * With the ai logger at INFO (every profile's level), a real request/reply round trip through
 * {@link QwenGatewayService} must leave neither the prompt nor the reply (health data) in the log.
 */
class QwenGatewayInfoLogCaptureTest {

    private static final String PROMPT = "Glucose 14.2 mmol/L, injected 6 units, note: pizza at lunch";
    private static final String REPLY = "Your glucose 14.2 after 6 units of insulin looks high";

    private HttpServer server;
    private final Logger logger = (Logger) LoggerFactory.getLogger(QwenGatewayService.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;
    private QwenGatewayService qwen;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] out;
            if (body.contains("\"stream\":true")) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                out = ("data: {\"choices\":[{\"delta\":{\"content\":\"" + REPLY + "\"}}]}\n\n"
                        + "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5},\"choices\":[]}\n\n"
                        + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                out = ("{\"choices\":[{\"message\":{\"content\":\"" + REPLY + "\"}}]}")
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();

        qwen = new QwenGatewayService(new ObjectMapper());
        ReflectionTestUtils.setField(qwen, "qwenEnabled", true);
        ReflectionTestUtils.setField(qwen, "qwenBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        ReflectionTestUtils.setField(qwen, "qwenModel", "test-model");
        ReflectionTestUtils.setField(qwen, "qwenVisionModel", "test-vision");
        ReflectionTestUtils.setField(qwen, "qwenLabelModel", "test-label");
        ReflectionTestUtils.setField(qwen, "qwenApiKey", "test-key");

        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
        server.stop(0);
    }

    @Test
    void streamingCallLogsSizesButNeitherPromptNorReply() throws Exception {
        LlmGatewayService.GatewayResult result = qwen.streamMarkdown(PROMPT, null, token -> { });
        assertThat(result.getRawOutput()).isEqualTo(REPLY);
        assertNoHealthDataLogged();
    }

    @Test
    void syncCallLogsSizesButNeitherPromptNorReply() throws Exception {
        assertThat(qwen.completeSync(PROMPT)).isEqualTo(REPLY);
        assertNoHealthDataLogged();
    }

    @Test
    void visionCallLogsSizesButNeitherPromptNorReply() throws Exception {
        assertThat(qwen.analyzeImagesSync(List.of("data:image/png;base64,AAAA"), PROMPT)).isEqualTo(REPLY);
        assertNoHealthDataLogged();
    }

    private void assertNoHealthDataLogged() {
        assertThat(appender.list).isNotEmpty();
        String logged = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertThat(logged).doesNotContain("14.2", "6 units", "pizza", "looks high");
        assertThat(appender.list).allMatch(e -> e.getLevel().isGreaterOrEqual(Level.INFO));
    }
}
