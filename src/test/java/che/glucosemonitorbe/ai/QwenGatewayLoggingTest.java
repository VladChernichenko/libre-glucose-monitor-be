package che.glucosemonitorbe.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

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
        assertThat(aiLevel(new ClassPathResource("application-prod.yml"))).hasToString("INFO");
    }

    @Test
    void baseConfigKeepsTheAiLoggerAtInfoSoARunWithoutProdLogsNoPrompts() throws Exception {
        // The test classpath has its own application.yml, so read the main one from the source tree.
        assertThat(aiLevel(new FileSystemResource("src/main/resources/application.yml"))).hasToString("INFO");
    }

    private static Object aiLevel(Resource yaml) throws Exception {
        assertThat(yaml.exists()).as(yaml.getDescription()).isTrue();
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load(yaml.getFilename(), yaml);
        return sources.stream()
                .map(ps -> ps.getProperty("logging.level.che.glucosemonitorbe.ai"))
                .filter(v -> v != null)
                .findFirst().orElse(null);
    }
}
