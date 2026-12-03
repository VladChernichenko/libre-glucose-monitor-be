package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.backtest.MealReplayHarness.Data;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.entity.Note;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Pins today's forecast: with every personal-food switch off, the forecast must stay bit-for-bit
 * what it was before the feature. The first run records {@code <replay.dir>/identity-baseline.json}
 * (outside the repository); later runs compare against it.
 *
 * <pre>
 * ./gradlew test --tests '*SwitchesOffIdentityTest' -i -Dreplay.dir=$HOME/replay-data/&lt;user&gt;
 * </pre>
 * Anchors are the meal notes (carbs &ge; 10) of the last 14 days of the export, forecast with Dalla Man
 * and with Gamma absorption, notes visible up to the anchor. Each point's {@code predictedGlucose}
 * is stored as {@link Double#doubleToLongBits}. Delete the file only to re-pin on purpose.
 */
class SwitchesOffIdentityTest {

    private static final double MEAL_CARBS_G = 10.0;
    private static final int DAYS = 14;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void forecastIsUnchangedWithSwitchesOff() throws Exception {
        String dir = System.getProperty("replay.dir");
        Assumptions.assumeTrue(dir != null && Files.isDirectory(Path.of(dir)), "replay.dir not set");
        Data d = MealReplayHarness.load(Path.of(dir));
        TreeSet<LocalDateTime> anchors = anchors(d);
        Assumptions.assumeFalse(anchors.isEmpty(), "no meal anchors in the last " + DAYS + " days");

        Map<String, List<String>> now = new LinkedHashMap<>();
        for (boolean gamma : new boolean[]{false, true}) {
            String model = gamma ? "gamma" : "dallaman";
            MealReplayHarness.Forecaster f = MealReplayHarness.hovorka(d, gamma);
            for (LocalDateTime t : anchors) {
                Double g0 = MealReplayHarness.cgmAt(d, t);
                if (g0 == null) continue;
                Double earlier = MealReplayHarness.cgmAt(d, t.minusMinutes(15));
                double trend = earlier == null ? 0.0 : (g0 - earlier) / 15.0;
                List<Note> visible = d.notes().stream().filter(n -> !n.getTimestamp().isAfter(t)).toList();
                List<String> points = new ArrayList<>();
                List<PredictionPointDTO> path = f.forecast(t, g0, trend, visible);
                if (path != null) {
                    for (PredictionPointDTO p : path) {
                        long bits = p.getPredictedGlucose() == null ? Long.MIN_VALUE
                                : Double.doubleToLongBits(p.getPredictedGlucose());
                        points.add(p.getTimestamp() + "=" + bits);
                    }
                }
                now.put(t + "|" + model, points);
            }
        }

        Path file = Path.of(dir).resolve("identity-baseline.json");
        if (!Files.exists(file)) {
            JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), now);
            System.out.printf("BASELINE RECORDED (%d anchors)%n", anchors.size());
            return;
        }
        Map<String, List<String>> before = JSON.readValue(file.toFile(), new TypeReference<>() {});
        int compared = 0;
        for (Map.Entry<String, List<String>> e : before.entrySet()) {
            List<String> cur = now.get(e.getKey());
            String[] key = e.getKey().split("\\|");
            if (cur == null) fail("anchor " + key[0] + " model " + key[1] + ": missing from this run");
            for (int i = 0; i < Math.max(cur.size(), e.getValue().size()); i++) {
                String a = i < e.getValue().size() ? e.getValue().get(i) : "<none>";
                String b = i < cur.size() ? cur.get(i) : "<none>";
                if (!a.equals(b)) {
                    fail("anchor " + key[0] + " model " + key[1] + " minute " + (i * 5) + " (point " + i + "): baseline "
                            + a + " now " + b);
                }
                compared++;
            }
        }
        if (now.size() != before.size()) fail("anchor/model count changed: baseline " + before.size() + " now " + now.size());
        System.out.printf("IDENTITY OK (%d anchors, %d points compared, 0 differing)%n", anchors.size(), compared);
    }

    private static TreeSet<LocalDateTime> anchors(Data d) {
        TreeSet<LocalDateTime> out = new TreeSet<>();
        if (d.notes().isEmpty()) return out;
        LocalDateTime last = d.notes().stream().map(Note::getTimestamp).max(LocalDateTime::compareTo).orElseThrow();
        LocalDateTime from = last.minusDays(DAYS);
        for (Note n : d.notes()) {
            double carbs = n.getCarbs() == null ? 0.0 : n.getCarbs();
            if (carbs >= MEAL_CARBS_G && !n.getTimestamp().isBefore(from)) out.add(n.getTimestamp());
        }
        return out;
    }
}
