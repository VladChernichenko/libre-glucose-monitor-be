package che.glucosemonitorbe.backtest;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.backtest.MealReplayHarness.Data;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/** Loads a {@code scripts/export-replay-data.sh} export for {@link MealReplayHarness#load}. */
final class MealReplayExport {

    private MealReplayExport() {}

    /** An export directory: {@code cgm.csv}, {@code notes.csv}, {@code settings.properties}. */
    static Data load(Path dir) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(dir.resolve("settings.properties"))) {
            p.load(r);
        }
        ZoneId zone = ZoneId.of(p.getProperty("timezone", "UTC"));
        UUID userId = UUID.nameUUIDFromBytes(dir.toAbsolutePath().toString().getBytes());

        UserSettingsDTO s = new UserSettingsDTO();
        s.setUserId(userId);
        s.setIsf(dbl(p, "isf"));
        s.setIsfBreakfast(dbl(p, "isfBreakfast"));
        s.setIsfLunch(dbl(p, "isfLunch"));
        s.setIsfDinner(dbl(p, "isfDinner"));
        s.setIsfNight(dbl(p, "isfNight"));
        s.setCsfFromRatio(MealWindow.BREAKFAST, dbl(p, "gramsPerUnitBreakfast"));
        s.setCsfFromRatio(MealWindow.LUNCH, dbl(p, "gramsPerUnitLunch"));
        s.setCsfFromRatio(MealWindow.DINNER, dbl(p, "gramsPerUnitDinner"));
        s.setCsfFromRatio(MealWindow.NIGHT, dbl(p, "gramsPerUnitNight"));
        s.setBodyWeightKg(dbl(p, "bodyWeightKg"));
        Double half = dbl(p, "carbHalfLife");
        s.setCarbHalfLife(half != null ? half.intValue() : 45);
        Double maxCob = dbl(p, "maxCOBDuration");
        s.setMaxCOBDuration(maxCob != null ? maxCob.intValue() : 240);
        Double rescue = dbl(p, "rescueCarbsG");
        s.setRescueCarbsG(rescue != null ? rescue.intValue() : null);
        s.setTimezone(zone.getId());

        Map<String, RapidInsulinIobParameters> curves = new HashMap<>();
        for (String k : p.stringPropertyNames()) {
            if (!k.startsWith("curve.")) continue;
            String[] v = p.getProperty(k).split("/");
            curves.put(k.substring("curve.".length()),
                    new RapidInsulinIobParameters(Double.parseDouble(v[0]), Double.parseDouble(v[1])));
        }
        curves.putIfAbsent("default", new RapidInsulinIobParameters(4.5, 55.0));
        Double basal = dbl(p, "basalDurationHours");

        return new Data(BacktestHarness.loadCgm(dir.resolve("cgm.csv")),
                loadNotes(dir.resolve("notes.csv"), zone, userId), s, curves,
                basal != null ? basal : BasalInsulinResolver.DEFAULT_DURATION_HOURS, zone);
    }

    private static List<Note> loadNotes(Path csv, ZoneId zone, UUID userId) throws IOException {
        List<String> lines = Files.readAllLines(csv);
        List<String> h = BacktestHarness.splitCsv(lines.get(0));
        List<Note> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            List<String> f = BacktestHarness.splitCsv(lines.get(i));
            LocalDateTime t = OffsetDateTime.parse(f.get(h.indexOf("timestamp")).trim())
                    .atZoneSameInstant(zone).toLocalDateTime();
            Note n = new Note(userId, t, num(f, h, "carbs"), num(f, h, "insulin"), str(f, h, "meal"));
            n.setId(UUID.randomUUID());
            String type = str(f, h, "type");
            if (type != null) n.setType(type);
            n.setInsulinCode(str(f, h, "insulin_code"));
            n.setNutritionProfile(str(f, h, "nutrition_profile"));
            out.add(n);
        }
        out.sort((a, b) -> a.getTimestamp().compareTo(b.getTimestamp()));
        return out;
    }

    private static Double dbl(Properties p, String k) {
        String v = p.getProperty(k);
        return v == null || v.isBlank() ? null : Double.valueOf(v.trim());
    }

    private static Double num(List<String> f, List<String> h, String col) {
        String v = str(f, h, col);
        return v == null ? null : Double.valueOf(v);
    }

    private static String str(List<String> f, List<String> h, String col) {
        int i = h.indexOf(col);
        if (i < 0 || i >= f.size()) return null;
        String v = f.get(i).trim();
        return v.isEmpty() ? null : v;
    }
}
