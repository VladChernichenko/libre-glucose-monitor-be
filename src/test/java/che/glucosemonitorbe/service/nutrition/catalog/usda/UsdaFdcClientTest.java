package che.glucosemonitorbe.service.nutrition.catalog.usda;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class UsdaFdcClientTest {

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> lastQuery = new AtomicReference<>();
    private volatile String body = "{\"foods\":[]}";
    private volatile int status = 200;
    private volatile long sleepMs = 0;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/foods/search", ex -> {
            requests.incrementAndGet();
            lastQuery.set(ex.getRequestURI().getRawQuery());
            try {
                if (sleepMs > 0) Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {
                return;
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            try {
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, b.length);
                ex.getResponseBody().write(b);
            } catch (java.io.IOException ignored) {
                // client gave up (timeout test)
            } finally {
                ex.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private UsdaFdcClient client(String key) {
        UsdaProperties p = new UsdaProperties();
        p.setApiKey(key);
        p.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        return new UsdaFdcClient(p, new ObjectMapper());
    }

    private static String food(long id, String desc, String cat, String nutrients) {
        return "{\"fdcId\":" + id + ",\"description\":\"" + desc + "\",\"dataType\":\"SR Legacy\","
                + "\"foodCategory\":\"" + cat + "\",\"foodNutrients\":[" + nutrients + "]}";
    }

    private static String n(int id, double v) {
        return "{\"nutrientId\":" + id + ",\"value\":" + v + "}";
    }

    @Test
    void quinoaHit() {
        body = "{\"foods\":[" + food(168917, "Quinoa, cooked", "Cereal Grains and Pasta",
                n(1005, 21.3) + "," + n(1079, 2.8) + "," + n(1003, 4.4) + "," + n(1004, 1.92) + "," + n(1008, 120)) + "]}";
        Optional<UsdaFood> r = client("k").searchGeneric("quinoa", Duration.ofSeconds(2));
        assertThat(r).isPresent();
        assertThat(r.get().fdcId()).isEqualTo(168917L);
        assertThat(r.get().description()).isEqualTo("Quinoa, cooked");
        assertThat(r.get().category()).isEqualTo("Cereal Grains and Pasta");
        assertThat(r.get().per100g().carbs100g()).isEqualTo(21.3);
        assertThat(r.get().per100g().fiber100g()).isEqualTo(2.8);
        assertThat(r.get().per100g().kcal100g()).isEqualTo(120);
        assertThat(lastQuery.get()).contains("query=quinoa").contains("dataType=Foundation,SR%20Legacy")
                .contains("pageSize=5").contains("api_key=k");
    }

    @Test
    void riceSkipsRiceCakesAndPicksPlainRice() {
        body = "{\"foods\":[" + food(1, "Rice cakes, brown rice, multigrain", "Snacks", n(1005, 80)) + ","
                + food(2, "Rice, white, long-grain, regular, cooked", "Cereal Grains and Pasta",
                n(1005, 28.2)) + "]}";
        Optional<UsdaFood> r = client("k").searchGeneric("rice", Duration.ofSeconds(2));
        assertThat(r).isPresent();
        assertThat(r.get().fdcId()).isEqualTo(2L);
        assertThat(r.get().per100g().fiber100g()).isZero();
    }

    @Test
    void brownRiceAcceptsReorderedDescription() {
        body = "{\"foods\":[" + food(3, "Rice, brown, long-grain, cooked", "Cereal Grains and Pasta",
                n(1005, 23)) + "]}";
        Optional<UsdaFood> r = client("k").searchGeneric("brown rice", Duration.ofSeconds(2));
        assertThat(r).isPresent();
        assertThat(r.get().fdcId()).isEqualTo(3L);
    }

    @Test
    void hitWithoutCarbsIsSkippedAndOtherDataTypeIgnored() {
        body = "{\"foods\":[" + food(1, "Quinoa, cooked", "x", n(1003, 4)) + ","
                + food(2, "Quinoa, raw", "x", n(1005, 64)).replace("SR Legacy", "Branded") + "]}";
        assertThat(client("k").searchGeneric("quinoa", Duration.ofSeconds(2))).isEmpty();
    }

    @Test
    void stalledServerReturnsEmptyWithinTimeout() {
        sleepMs = 2000;
        long t0 = System.nanoTime();
        Optional<UsdaFood> r = client("k").searchGeneric("quinoa", Duration.ofMillis(500));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(r).isEmpty();
        assertThat(ms).isLessThan(1000);
    }

    @Test
    void blankKeyMakesNoRequest() {
        UsdaFdcClient c = client("  ");
        assertThat(c.enabled()).isFalse();
        assertThat(c.searchGeneric("quinoa", Duration.ofSeconds(1))).isEmpty();
        assertThat(requests.get()).isZero();
    }

    @Test
    void non2xxAndMalformedJsonReturnEmpty() {
        status = 500;
        body = "oops";
        assertThat(client("k").searchGeneric("quinoa", Duration.ofSeconds(1))).isEmpty();
        status = 200;
        assertThat(client("k").searchGeneric("quinoa", Duration.ofSeconds(1))).isEmpty();
    }

    @Test
    void blackBeansSkipsTheDryMatureSeedsForm() {
        body = "{\"foods\":[" + food(1, "Beans, black, mature seeds, raw", "Legumes", n(1005, 62.4)) + ","
                + food(2, "Beans, black, mature seeds, cooked, boiled, without salt", "Legumes",
                n(1005, 23.7)) + "]}";
        Optional<UsdaFood> r = client("k").searchGeneric("black beans", Duration.ofSeconds(2));
        assertThat(r).isPresent();
        assertThat(r.get().fdcId()).isEqualTo(2L);
        assertThat(r.get().per100g().carbs100g()).isEqualTo(23.7);
    }

    @Test
    void splitPeasSkipsTheDryMatureSeedsForm() {
        body = "{\"foods\":[" + food(1, "Peas, green, split, mature seeds, raw", "Legumes", n(1005, 60.4)) + ","
                + food(2, "Peas, split, mature seeds, cooked, boiled, without salt", "Legumes",
                n(1005, 21.1)) + "]}";
        Optional<UsdaFood> r = client("k").searchGeneric("split peas", Duration.ofSeconds(2));
        assertThat(r).isPresent();
        assertThat(r.get().fdcId()).isEqualTo(2L);
    }

    @Test
    void farroSkipsTheDryFormUnlessDryIsAsked() {
        String dry = food(1, "Farro, pearled, dry, raw", "Cereal Grains and Pasta", n(1005, 72));
        String cooked = food(2, "Farro, pearled, cooked", "Cereal Grains and Pasta", n(1005, 26));
        body = "{\"foods\":[" + dry + "," + cooked + "]}";
        assertThat(client("k").searchGeneric("farro", Duration.ofSeconds(2)).orElseThrow().fdcId()).isEqualTo(2L);

        body = "{\"foods\":[" + dry + "]}";
        assertThat(client("k").searchGeneric("farro", Duration.ofSeconds(2))).isEmpty();
        assertThat(client("k").searchGeneric("dry farro", Duration.ofSeconds(2)).orElseThrow().fdcId())
                .isEqualTo(1L);
    }
}
