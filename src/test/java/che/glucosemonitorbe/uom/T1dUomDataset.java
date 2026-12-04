package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine;
import che.glucosemonitorbe.service.nutrition.FoodCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Loader for the T1D-UOM dataset (University of Manchester, 16 Type-1 subjects, 2023-2024): one CSV
 * per subject and data kind ({@code Glucose Data/UoMGlucose####.csv}, {@code Insulin Data/Bolus Data/
 * UoMBolus####.csv}, {@code Insulin Data/Basal Data/UoMBasal####.csv}, {@code Nutrition Data/
 * UoMNutrition####.csv}).
 *
 * <p>Differences from the HUPA/AZT1D loaders this mirrors:</p>
 * <ul>
 *   <li>Timestamps are {@code dd/MM/yyyy HH:mm[:ss]} (the README says MM/DD, the files are DD/MM),
 *       local wall time, carried on the UTC epoch like the other loaders.</li>
 *   <li>CGM is already mmol/L.</li>
 *   <li>Meals and boluses live in separate files, so the observed carb ratio pairs each meal with the
 *       largest bolus within [-20, +30] min.</li>
 *   <li>Meals carry protein/fat/fibre, passed through to the replay like the live notes.</li>
 *   <li>Basal is either pump rates (kind {@code R}, U/h, piecewise constant) or long-acting doses
 *       (kind {@code L}, U). Neither is injected as insulin - the predictor treats basal as balancing
 *       endogenous glucose (as for HUPA/AZT1D). Long-acting logging is sparse for several subjects,
 *       so injecting it would add insulin on logged days only.</li>
 *   <li>Logging covers only part of the CGM record, so CGM is cut to the window where both meals and
 *       boluses were being logged; outside it every meal would be "unlogged".</li>
 * </ul>
 */
public final class T1dUomDataset {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("d/M/yyyy H:mm[:ss]");

    private static final double MGDL_PER_MMOL = 18.0182;
    private static final double RULE_1800 = 1800.0;
    private static final double MODEL_ISF_SCALE = 0.5;
    private static final double U_PER_KG_DAY = 0.55;
    private static final double DEFAULT_ISF_MMOL = 2.2;
    private static final double DEFAULT_WEIGHT = 70.0;
    private static final double MIN_WEIGHT = 40.0, MAX_WEIGHT = 120.0;
    private static final double MIN_PLAUSIBLE_TDD = 10.0, MAX_PLAUSIBLE_TDD = 130.0;
    private static final double MAX_SINGLE_BOLUS = 30.0;
    private static final double MAX_BASAL_RATE = 10.0;
    private static final long MAX_RATE_SEGMENT_MS = 12L * 3_600_000L;

    private static final long PAIR_BEFORE_MS = 20L * 60_000L, PAIR_AFTER_MS = 30L * 60_000L;
    private static final double MIN_PAIR_CARBS = 10.0, MIN_PAIR_BOLUS = 0.5;

    private static final int BREAKFAST_START = 5, BREAKFAST_END = 11;
    private static final int LUNCH_START = 11, LUNCH_END = 16;
    private static final int DINNER_START = 16, DINNER_END = 22;
    private static final int MIN_WINDOW_MEALS = 3;
    private static final double WINDOW_RATIO_MIN = 0.6, WINDOW_RATIO_MAX = 1.6;

    static final String FOOD_KEY_PREFIX = "tag:";
    private static final String NOT_REPORTED = "Not Reported";

    private T1dUomDataset() {}

    public record Subject(String id,
                          List<PredictionReplayEngine.Reading> cgm,
                          List<PredictionReplayEngine.Event> events,
                          Profile profile) {}

    /**
     * Per-subject settings estimated from the subject's own logs. {@code isfMmolPerU} is on the
     * Hovorka model scale (clinical 1800-rule ISF × 0.5); {@code isfClinicalMmolPerU} is the clinical one.
     */
    public record Profile(String therapy, double loggedDays, int meals, int boluses,
                          double bolusPerDayU, double basalPerDayU, double tddU,
                          double carbRatioGPerU, int crPairs,
                          double crBreakfast, double crLunch, double crDinner,
                          double isfClinicalMmolPerU, double isfMmolPerU, double weightKg,
                          boolean plausible) {}

    public static List<Subject> loadAll(Path root) throws IOException {
        return loadAll(root, null);
    }

    /** As {@link #loadAll(Path)}, with dish-tag food shares and catalog GIs ({@link #load(Path, String, FoodCatalog)}). */
    public static List<Subject> loadAll(Path root, FoodCatalog catalogOrNull) throws IOException {
        List<Subject> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(root.resolve("Glucose Data"))) {
            for (Path g : s.filter(p -> p.getFileName().toString().matches("UoMGlucose\\d+\\.csv")).sorted().toList()) {
                String id = g.getFileName().toString().replaceAll("\\D", "");
                Subject subject = load(root, id, catalogOrNull);
                if (subject != null) out.add(subject);
            }
        }
        return out;
    }

    /**
     * {@link #load(Path, String, FoodCatalog)} without a catalog. Null when the subject has no meal or no bolus
     * log (nothing to replay against).
     */
    public static Subject load(Path root, String id) throws IOException {
        return load(root, id, null);
    }

    /**
     * Null when the subject has no meal or no bolus log. Each meal with carbs carries its dish tag
     * ({@code meal_tag}) as one food share of all its carbs, keyed {@link #foodKey(String)}; a blank or
     * "Not Reported" tag carries none. With a catalog, a tag whose exact lookup ({@link FoodCatalog#findExact})
     * has a GI gives the meal that GI; otherwise the meal keeps the default (no GI).
     */
    public static Subject load(Path root, String id, FoodCatalog catalogOrNull) throws IOException {
        List<String[]> glucose = read(root.resolve("Glucose Data/UoMGlucose" + id + ".csv"));
        List<String[]> bolus = read(root.resolve("Insulin Data/Bolus Data/UoMBolus" + id + ".csv"));
        List<String[]> basal = read(root.resolve("Insulin Data/Basal Data/UoMBasal" + id + ".csv"));
        List<String[]> meals = read(root.resolve("Nutrition Data/UoMNutrition" + id + ".csv"));
        if (bolus.isEmpty() || meals.isEmpty()) return null;

        List<long[]> boluses = new ArrayList<>();        // [epoch, dose*1000]
        List<PredictionReplayEngine.Event> events = new ArrayList<>();
        long bolusFirst = Long.MAX_VALUE, bolusLast = Long.MIN_VALUE;
        double bolusSum = 0;
        for (String[] r : bolus) {
            long t = ts(r[0]);
            double u = d(r, 1);
            if (t < 0 || !(u > 0) || u > MAX_SINGLE_BOLUS) continue;
            boluses.add(new long[]{t, Math.round(u * 1000)});
            bolusFirst = Math.min(bolusFirst, t);
            bolusLast = Math.max(bolusLast, t);
            bolusSum += u;
        }
        // A bolus with no meal logged from 30 min before to 60 min after is treated as a correction,
        // the only kind of dose the calibrator trusts to identify ISF.
        List<Long> mealTimes = new ArrayList<>();
        for (String[] r : meals) {
            long t = ts(r[0]);
            if (t >= 0 && d(r, 3) > 0) mealTimes.add(t);
        }
        for (long[] b : boluses) {
            boolean nearMeal = false;
            for (long mt : mealTimes) {
                if (mt >= b[0] - 60L * 60_000L && mt <= b[0] + 30L * 60_000L) { nearMeal = true; break; }
            }
            PredictionReplayEngine.Event e = new PredictionReplayEngine.Event(b[0], 0, b[1] / 1000.0, false, 0, 0, 0);
            events.add(nearMeal ? e : e.asCorrection());
        }

        long mealFirst = Long.MAX_VALUE, mealLast = Long.MIN_VALUE;
        int mealCount = 0;
        List<Double> cr = new ArrayList<>(), crB = new ArrayList<>(), crL = new ArrayList<>(), crD = new ArrayList<>();
        for (String[] r : meals) {
            long t = ts(r[0]);
            double carbs = d(r, 3), prot = d(r, 4), fat = d(r, 5), fibre = d(r, 6);
            if (t < 0 || (carbs <= 0 && prot <= 0 && fat <= 0)) continue;
            mealFirst = Math.min(mealFirst, t);
            mealLast = Math.max(mealLast, t);
            mealCount++;
            events.add(mealEvent(t, carbs, prot, fat, fibre, r.length > 2 ? r[2] : "", catalogOrNull));
            if (carbs >= MIN_PAIR_CARBS) {
                double best = 0;
                for (long[] b : boluses) {
                    if (b[0] >= t - PAIR_BEFORE_MS && b[0] <= t + PAIR_AFTER_MS) best = Math.max(best, b[1] / 1000.0);
                }
                if (best >= MIN_PAIR_BOLUS) {
                    double ratio = carbs / best;
                    cr.add(ratio);
                    int h = (int) ((t / 3_600_000L) % 24L);
                    if (h >= BREAKFAST_START && h < BREAKFAST_END) crB.add(ratio);
                    else if (h >= LUNCH_START && h < LUNCH_END) crL.add(ratio);
                    else if (h >= DINNER_START && h < DINNER_END) crD.add(ratio);
                }
            }
        }
        if (mealCount == 0 || boluses.isEmpty()) return null;

        long winStart = Math.max(bolusFirst, mealFirst), winEnd = Math.min(bolusLast, mealLast);
        if (winEnd <= winStart) return null;

        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (String[] r : glucose) {
            long t = ts(r[0]);
            double v = d(r, 1);
            if (t >= winStart && t <= winEnd && v > 1.0 && v < 35.0) cgm.add(new PredictionReplayEngine.Reading(t, v));
        }
        cgm.sort((a, b) -> Long.compare(a.epochMs(), b.epochMs()));

        double loggedDays = Math.max(1.0, (winEnd - winStart) / 86_400_000.0);
        double bolusInWindow = 0;
        for (long[] b : boluses) if (b[0] >= winStart && b[0] <= winEnd) bolusInWindow += b[1] / 1000.0;
        double bolusPerDay = bolusInWindow / loggedDays;

        String therapy = basal.isEmpty() ? "?" : (basal.get(0).length > 2 && basal.get(0)[2].trim().equals("L") ? "MDI" : "pump");
        double basalPerDay = therapy.equals("MDI") ? mdiBasalPerDay(basal)
                : therapy.equals("pump") ? pumpBasalPerDay(basal) : Double.NaN;

        double tdd = bolusPerDay + (Double.isNaN(basalPerDay) ? bolusPerDay : basalPerDay); // no basal log -> assume 50/50
        boolean plausible = tdd >= MIN_PLAUSIBLE_TDD && tdd <= MAX_PLAUSIBLE_TDD;
        double isfClin = plausible ? (RULE_1800 / tdd) / MGDL_PER_MMOL : DEFAULT_ISF_MMOL / MODEL_ISF_SCALE;
        double isfModel = isfClin * MODEL_ISF_SCALE;
        double weight = plausible ? Math.max(MIN_WEIGHT, Math.min(MAX_WEIGHT, tdd / U_PER_KG_DAY)) : DEFAULT_WEIGHT;
        double crAll = cr.isEmpty() ? (tdd > 0 ? 500.0 / tdd : Double.NaN) : median(cr);

        Profile p = new Profile(therapy, loggedDays, mealCount, boluses.size(), bolusPerDay, basalPerDay, tdd,
                crAll, cr.size(), win(crB, crAll), win(crL, crAll), win(crD, crAll),
                isfClin, isfModel, weight, plausible);
        return new Subject(id, cgm, events, p);
    }

    /** The food key of a dish tag ({@code "tag:"} + lower-cased tag); null for a blank or "Not Reported" tag. */
    static String foodKey(String tag) {
        String t = tag == null ? "" : tag.trim();
        return t.isEmpty() || t.equalsIgnoreCase(NOT_REPORTED) ? null : FOOD_KEY_PREFIX + t.toLowerCase(Locale.ROOT);
    }

    /** The dish tag of a food key from {@link #foodKey(String)}. */
    static String dishOf(String foodKey) {
        return foodKey.substring(FOOD_KEY_PREFIX.length());
    }

    private static PredictionReplayEngine.Event mealEvent(long t, double carbs, double prot, double fat, double fibre,
                                                          String tag, FoodCatalog catalog) {
        String key = foodKey(tag);
        double gi = 0.0;   // no estimate: the gut model's default
        if (key != null && catalog != null) {
            FoodCatalog.Match m = catalog.findExact(dishOf(key));
            if (m != null && m.gi() != null) gi = m.gi();
        }
        PredictionReplayEngine.Event e = new PredictionReplayEngine.Event(t, Math.max(0, carbs), 0, false,
                Math.max(0, prot), Math.max(0, fat), Math.max(0, fibre), false, gi);
        // Shares only for carbs > 0, as the live breakdown keeps only items with carbs (FoodShares.of).
        return key != null && carbs > 0 ? e.withFoodShares(List.of(new FoodShare(key, carbs))) : e;
    }

    /** Median per-day long-acting total over days with at least one logged dose. */
    private static double mdiBasalPerDay(List<String[]> rows) {
        Map<LocalDate, Double> perDay = new TreeMap<>();
        for (String[] r : rows) {
            long t = ts(r[0]);
            double u = d(r, 1);
            if (t < 0 || !(u > 0) || u > 150) continue;
            perDay.merge(LocalDateTime.ofEpochSecond(t / 1000, 0, ZoneOffset.UTC).toLocalDate(), u, Double::sum);
        }
        return perDay.isEmpty() ? Double.NaN : median(new ArrayList<>(perDay.values()));
    }

    /** Pump rates [U/h] integrated piecewise-constant; segments over 12 h are treated as gaps. */
    private static double pumpBasalPerDay(List<String[]> rows) {
        Map<Long, Double> byTs = new TreeMap<>();
        for (String[] r : rows) {
            long t = ts(r[0]);
            double rate = d(r, 1);
            if (t < 0 || rate < 0 || rate > MAX_BASAL_RATE) continue;
            byTs.put(t, rate); // last row wins on duplicate timestamps
        }
        List<Map.Entry<Long, Double>> e = new ArrayList<>(byTs.entrySet());
        double units = 0, hours = 0;
        for (int i = 0; i + 1 < e.size(); i++) {
            long dt = e.get(i + 1).getKey() - e.get(i).getKey();
            if (dt <= 0 || dt > MAX_RATE_SEGMENT_MS) continue;
            double h = dt / 3_600_000.0;
            units += e.get(i).getValue() * h;
            hours += h;
        }
        return hours < 24 ? Double.NaN : units / hours * 24.0;
    }

    private static double win(List<Double> xs, double overall) {
        if (xs.size() < MIN_WINDOW_MEALS || !(overall > 0)) return overall;
        double ratio = median(xs) / overall;
        return overall * Math.max(WINDOW_RATIO_MIN, Math.min(WINDOW_RATIO_MAX, ratio));
    }

    private static List<String[]> read(Path p) throws IOException {
        if (!Files.exists(p)) return List.of();
        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
        List<String[]> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String l = lines.get(i);
            if (!l.isBlank()) out.add(splitCsvLine(l));
        }
        return out;
    }

    /**
     * One CSV line as fields (RFC 4180): a field in double quotes may hold commas, {@code ""} inside it is one
     * quote; empty fields are kept. A line without quotes splits exactly as {@code split(",", -1)}.
     */
    static String[] splitCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c != '"') {
                    field.append(c);
                } else if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        out.add(field.toString());
        return out.toArray(String[]::new);
    }

    private static long ts(String s) {
        try {
            return LocalDateTime.parse(s.replace("﻿", "").trim(), TS).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (Exception e) {
            return -1;
        }
    }

    private static double d(String[] r, int i) {
        if (i >= r.length) return 0;
        try {
            String s = r[i].trim();
            return s.isEmpty() ? 0 : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double median(List<Double> xs) {
        List<Double> s = new ArrayList<>(xs);
        s.sort(Double::compareTo);
        int n = s.size();
        return n == 0 ? Double.NaN : (n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2.0);
    }
}
