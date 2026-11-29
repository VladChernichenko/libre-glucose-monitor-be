package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tolerant parser for the Sydney GI CSV (BOM, ',' or ';' separator, RFC-4180 quotes).
 *
 * <p>Every GI is returned on the glucose scale (glucose = 100). Tests made against white bread
 * read about 1.4× higher, so a reference mentioning "bread" is multiplied by {@value #BREAD_TO_GLUCOSE}.
 * A missing reference is assumed to be glucose (with a warning); any other reference is rejected.
 */
public final class SydneyGiCsv {

    static final double BREAD_TO_GLUCOSE = 0.7;

    private static final Set<String> FOOD_ID = Set.of("food id", "id", "foodid");
    private static final Set<String> NAME = Set.of("food name", "name", "food");
    private static final Set<String> GI = Set.of("gi", "glycemic index", "gi (glucose = 100)");
    private static final Set<String> GL = Set.of("gl", "glycemic load");
    private static final Set<String> SERVE = Set.of("serve size g", "serve (g)", "serving size (g)");
    private static final Set<String> CARBS = Set.of("available carb (g/serve)", "carbs per serve");
    private static final Set<String> COUNTRY = Set.of("country");
    private static final Set<String> REFERENCE = Set.of("reference food & time period", "reference");

    public record ParseResult(List<SydneyGiRow> rows, List<String> rejected, List<String> warnings) {}

    private SydneyGiCsv() {}

    public static ParseResult parse(Reader in) {
        List<String[]> records = new ArrayList<>();
        List<Integer> lineNumbers = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(in)) {
            String text = readAll(br);
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            char sep = detectSeparator(text);
            splitRecords(text, sep, records, lineNumbers);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (records.isEmpty()) {
            throw new IllegalArgumentException("CSV is empty: missing column 'name'");
        }
        String[] header = records.get(0);
        int iId = col(header, FOOD_ID), iName = col(header, NAME), iGi = col(header, GI);
        if (iName < 0) {
            throw new IllegalArgumentException("CSV is missing required column 'name'");
        }
        if (iGi < 0) {
            throw new IllegalArgumentException("CSV is missing required column 'gi'");
        }
        int iGl = col(header, GL), iServe = col(header, SERVE), iCarbs = col(header, CARBS);
        int iCountry = col(header, COUNTRY), iRef = col(header, REFERENCE);

        List<SydneyGiRow> rows = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (iRef < 0) {
            warnings.add("no reference column: every GI assumed to be on the glucose scale");
        }
        for (int r = 1; r < records.size(); r++) {
            String[] f = records.get(r);
            int line = lineNumbers.get(r);
            String name = cell(f, iName);
            Double gi = number(cell(f, iGi));
            if (name.isEmpty() || gi == null || gi < 1 || gi > 150) {
                rejected.add("line " + line + ": invalid name/GI '" + cell(f, iGi) + "'");
                continue;
            }
            String country = cell(f, iCountry);
            String reference = cell(f, iRef);
            String ref = reference.toLowerCase(Locale.ROOT);
            if (ref.contains("bread")) {
                gi = Math.round(gi * BREAD_TO_GLUCOSE * 10.0) / 10.0;
            } else if (ref.isEmpty()) {
                if (iRef >= 0) {
                    warnings.add("line " + line + ": no reference food, GI assumed to be on the glucose scale");
                }
            } else if (!ref.contains("glucose")) {
                rejected.add("line " + line + ": unknown reference food '" + reference + "'");
                continue;
            }
            String id = iId >= 0 && !cell(f, iId).isEmpty()
                    ? cell(f, iId) : sha1(name + "|" + country + "|" + reference);
            rows.add(new SydneyGiRow(id, name, gi, number(cell(f, iGl)), number(cell(f, iServe)),
                    number(cell(f, iCarbs)), country.isEmpty() ? null : country,
                    reference.isEmpty() ? null : reference));
        }
        return new ParseResult(rows, rejected, warnings);
    }

    private static String readAll(BufferedReader br) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = br.read(buf)) > 0) {
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static char detectSeparator(String text) {
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        long semis = first.chars().filter(c -> c == ';').count();
        long commas = first.chars().filter(c -> c == ',').count();
        return semis > commas ? ';' : ',';
    }

    private static void splitRecords(String text, char sep, List<String[]> out, List<Integer> lines) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        int line = 1, recordLine = 1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    if (c == '\n') {
                        line++;
                    }
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == sep) {
                fields.add(cur.toString());
                cur.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                fields.add(cur.toString());
                cur.setLength(0);
                flush(fields, recordLine, out, lines);
                line++;
                recordLine = line;
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString());
        flush(fields, recordLine, out, lines);
    }

    private static void flush(List<String> fields, int line, List<String[]> out, List<Integer> lines) {
        boolean blank = fields.stream().allMatch(s -> s.trim().isEmpty());
        if (!blank) {
            out.add(fields.toArray(new String[0]));
            lines.add(line);
        }
        fields.clear();
    }

    private static int col(String[] header, Set<String> aliases) {
        for (int i = 0; i < header.length; i++) {
            if (aliases.contains(header[i].trim().toLowerCase(Locale.ROOT))) {
                return i;
            }
        }
        return -1;
    }

    private static String cell(String[] f, int i) {
        return i >= 0 && i < f.length ? f[i].trim() : "";
    }

    private static Double number(String s) {
        if (s.isEmpty()) {
            return null;
        }
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String sha1(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
