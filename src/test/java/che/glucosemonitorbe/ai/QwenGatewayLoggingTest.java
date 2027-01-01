package che.glucosemonitorbe.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Provider errors and prod log levels must keep prompts and replies (health data) out of the logs. */
class QwenGatewayLoggingTest {

    private final QwenGatewayService qwen = new QwenGatewayService(new ObjectMapper());

    @Test
    void errorCodeIsTakenWithoutTheMessage() {
        String body = "{\"error\":{\"code\":\"InvalidParameter\",\"message\":\"glucose 14.2, 6 units\"}}";
        assertThat(qwen.providerErrorCode(body)).isEqualTo("InvalidParameter");
    }

    @Test
    void errorTypeOrTopLevelCodeAreFallbacks() {
        assertThat(qwen.providerErrorCode("{\"error\":{\"type\":\"rate_limit\",\"message\":\"x\"}}"))
                .isEqualTo("rate_limit");
        assertThat(qwen.providerErrorCode("{\"code\":\"Throttling\",\"message\":\"x\"}")).isEqualTo("Throttling");
    }

    @Test
    void bodiesWithoutACodeNeverComeBackAsText() {
        assertThat(qwen.providerErrorCode("{\"error\":{\"message\":\"my notes\"}}")).isEqualTo("unknown");
        assertThat(qwen.providerErrorCode("upstream said: my notes")).isEqualTo("unparsed");
        assertThat(qwen.providerErrorCode("")).isEqualTo("none");
        assertThat(qwen.providerErrorCode(null)).isEqualTo("none");
    }

    @Test
    void prodProfileKeepsTheAiLoggerAtInfo() throws Exception {
        List<PropertySource<?>> prod = new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml"));
        Object level = prod.stream()
                .map(ps -> ps.getProperty("logging.level.che.glucosemonitorbe.ai"))
                .filter(v -> v != null)
                .findFirst().orElse(null);
        assertThat(level).hasToString("INFO");
    }
}
