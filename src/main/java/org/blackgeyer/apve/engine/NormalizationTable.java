package org.blackgeyer.apve.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.function.UnaryOperator;

/**
 * Immutable, fully compiled normalization table loaded from normalizationTable.json.
 * Parsing and validation live here (single source of truth); FoolProof only maps the issues to ConfigErrors.
 */
public final class NormalizationTable {

    public static final String FILE_NAME = "normalizationTable.json";
    public static final int SCHEMA_VERSION = 1;

    private static final int MAX_JSON_CHARS = 1_000_000;
    private static final java.util.regex.Pattern VALUE_FORMAT = java.util.regex.Pattern.compile("[a-z0-9 ._-]{0,8}");

    /** severity: 1-3 = entry skipped / degraded, 4 = table unusable (critical). */
    public record Issue(String path, String message, int severity) {}

    /** table == null if at least one severity-4 issue was found. */
    public record ParseResult(NormalizationTable table, List<Issue> issues, List<String> warnings) {}

    private record Stage(Map<Integer, String> charMap, boolean useTranslit,
                         Pattern preStrip, Pattern strip, boolean collapse) {}

    private final Normalizer.Form unicodeForm;
    private final Pattern colorPattern;
    private final Pattern invisiblePattern;
    private final Pattern combiningPattern;
    private final String[] translit;
    private final Pattern domainDotPattern;
    private final String domainDotReplacement;
    private final Pattern domainSpacingPattern;
    private final Stage smart;
    private final Stage rude;
    private final Stage despondent;

    private NormalizationTable(Normalizer.Form unicodeForm, Pattern colorPattern, Pattern invisiblePattern,
                               Pattern combiningPattern, String[] translit, Pattern domainDotPattern,
                               String domainDotReplacement, Pattern domainSpacingPattern,
                               Stage smart, Stage rude, Stage despondent) {
        this.unicodeForm = unicodeForm;
        this.colorPattern = colorPattern;
        this.invisiblePattern = invisiblePattern;
        this.combiningPattern = combiningPattern;
        this.translit = translit;
        this.domainDotPattern = domainDotPattern;
        this.domainDotReplacement = domainDotReplacement;
        this.domainSpacingPattern = domainSpacingPattern;
        this.smart = smart;
        this.rude = rude;
        this.despondent = despondent;
    }

    // ------------------------------------------------------------------ normalization

    public String smart(String input) { return apply(smart, input); }
    public String rude(String input) { return apply(rude, input); }
    public String despondent(String input) { return apply(despondent, input); }

    public String domain(String input) {
        String str = baseClean(input);
        if (str.isEmpty()) return "";
        str = domainDotPattern.matcher(str).replaceAll(domainDotReplacement);
        return domainSpacingPattern.matcher(str).replaceAll(".");
    }

    private String baseClean(String input) {
        if (input == null || input.trim().isEmpty()) return "";
        String str = colorPattern.matcher(input).replaceAll("");
        str = invisiblePattern.matcher(str).replaceAll("");
        str = Normalizer.normalize(str, unicodeForm);
        str = str.toLowerCase(Locale.ROOT);
        return combiningPattern.matcher(str).replaceAll("");
    }

    private String apply(Stage stage, String input) {
        String str = baseClean(input);
        if (str.isEmpty()) return "";

        if (stage.preStrip() != null) {
            str = stage.preStrip().matcher(str).replaceAll("");
        }

        boolean hasCharMap = !stage.charMap().isEmpty();
        StringBuilder builder = new StringBuilder(str.length());
        for (int i = 0; i < str.length(); ) {
            int cp = str.codePointAt(i);
            String replacement = hasCharMap ? stage.charMap().get(cp) : null;
            if (replacement == null && stage.useTranslit() && cp < translit.length) {
                replacement = translit[cp];
            }
            if (replacement != null) {
                builder.append(replacement);
            } else {
                builder.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }

        str = stage.strip().matcher(builder).replaceAll("");
        if (stage.collapse()) str = collapseDuplicates(str);
        return str.trim();
    }

    private static String collapseDuplicates(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder result = new StringBuilder(text.length());
        int last = -1;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp != last) {
                result.appendCodePoint(cp);
                last = cp;
            }
            i += Character.charCount(cp);
        }
        return result.toString();
    }

    // ------------------------------------------------------------------ loading

    /** Loads the default table packed inside the JAR. */
    public static NormalizationTable loadBundled() {
        try (InputStream in = NormalizationTable.class.getResourceAsStream("/" + FILE_NAME)) {
            if (in == null) throw new IllegalStateException(FILE_NAME + " is missing inside the plugin JAR.");
            ParseResult result = parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (result.table() == null) {
                throw new IllegalStateException("Bundled " + FILE_NAME + " is invalid: " + result.issues());
            }
            return result.table();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read bundled " + FILE_NAME, e);
        }
    }

    public static ParseResult parse(String json) {
        List<Issue> issues = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        JsonObject root = readRoot(json, issues);
        if (root == null) return new ParseResult(null, issues, warnings);

        warnUnknown(root, Set.of("schema-version", "father", "smart", "rude", "despondent"), "", warnings);

        JsonElement ver = root.get("schema-version");
        if (ver == null || !ver.isJsonPrimitive() || !ver.getAsJsonPrimitive().isNumber()
                || ver.getAsDouble() != SCHEMA_VERSION) {
            issues.add(fatal("schema-version", "Missing or unsupported 'schema-version' (expected " + SCHEMA_VERSION + ")."));
        }

        // ---- father
        Normalizer.Form form = null;
        Pattern color = null, invisible = null, combining = null;
        String[] translit = null;
        Pattern dotPattern = null, spacingPattern = null;
        String dotReplacement = null;

        JsonObject father = section(root, "father", "", issues);
        if (father != null) {
            warnUnknown(father, Set.of("unicode-form", "color-pattern", "invisible-pattern",
                    "combining-marks-pattern", "translit", "domain"), "father", warnings);

            String formName = string(father, "unicode-form", "father", issues);
            if (formName != null) {
                try {
                    form = Normalizer.Form.valueOf(formName.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    issues.add(fatal("father.unicode-form",
                            "Unknown form '" + formName + "'. Allowed: NFC, NFD, NFKC, NFKD."));
                }
            }
            color = pattern(father, "color-pattern", "father", true, issues);
            invisible = pattern(father, "invisible-pattern", "father", true, issues);
            combining = pattern(father, "combining-marks-pattern", "father", true, issues);

            JsonObject tr = section(father, "translit", "father", issues);
            if (tr != null) translit = parseTranslit(tr, issues, warnings);

            JsonObject dom = section(father, "domain", "father", issues);
            if (dom != null) {
                warnUnknown(dom, Set.of("dot-pattern", "dot-replacement", "dot-spacing-pattern"), "father.domain", warnings);
                dotPattern = pattern(dom, "dot-pattern", "father.domain", true, issues);
                spacingPattern = pattern(dom, "dot-spacing-pattern", "father.domain", true, issues);
                String repl = string(dom, "dot-replacement", "father.domain", issues);
                if (repl != null) dotReplacement = Matcher.quoteReplacement(repl);
            }
        }

        // ---- brothers
        Stage smart = parseStage(root, "smart", issues, warnings);
        Stage rude = parseStage(root, "rude", issues, warnings);
        Stage despondent = parseStage(root, "despondent", issues, warnings);

        if (hasFatal(issues)) return new ParseResult(null, issues, warnings);

        NormalizationTable table = new NormalizationTable(form, color, invisible, combining, translit,
                dotPattern, dotReplacement, spacingPattern, smart, rude, despondent);
        table.probe(issues);

        return new ParseResult(hasFatal(issues) ? null : table, issues, warnings);
    }

    /** Sanity self-test: a table that eats ordinary text is considered wrecked. */
    private void probe(List<Issue> issues) {
        Map<String, UnaryOperator<String>> stages = new LinkedHashMap<>();
        stages.put("smart", this::smart);
        stages.put("rude", this::rude);
        stages.put("despondent", this::despondent);

        for (Map.Entry<String, UnaryOperator<String>> e : stages.entrySet()) {
            try {
                if (e.getValue().apply("Hello World").replace(" ", "").isEmpty()) {
                    issues.add(fatal(e.getKey(), "Self-test failed: plain Latin text 'Hello World' is normalized to an empty string. "
                            + "One of the patterns (father.* or " + e.getKey() + ".*) destroys all text."));
                } else if (e.getValue().apply("привет").replace(" ", "").isEmpty()) {
                    issues.add(new Issue(e.getKey(), "Self-test: Cyrillic text is normalized to an empty string, "
                            + "Cyrillic violations will not be detected (check father.translit).", 3));
                }
            } catch (RuntimeException ex) {
                issues.add(fatal(e.getKey(), "Self-test threw an exception: " + ex));
            }
        }
        try {
            if (domain("example.com").isBlank()) {
                issues.add(fatal("father.domain", "Self-test failed: 'example.com' is normalized to an empty string."));
            }
        } catch (RuntimeException ex) {
            issues.add(fatal("father.domain", "Self-test threw an exception: " + ex));
        }
    }

    // ------------------------------------------------------------------ parsing helpers

    private static Stage parseStage(JsonObject root, String name, List<Issue> issues, List<String> warnings) {
        JsonObject s = section(root, name, "", issues);
        if (s == null) return null;

        warnUnknown(s, Set.of("char-map", "use-translit", "pre-strip-pattern", "strip-pattern", "collapse-duplicates"),
                name, warnings);

        Map<Integer, String> charMap = new HashMap<>();
        JsonElement cm = s.get("char-map");
        if (cm != null && !cm.isJsonNull()) {
            if (!cm.isJsonObject()) {
                issues.add(fatal(name + ".char-map", "Must be a JSON object."));
            } else {
                for (Map.Entry<String, JsonElement> en : cm.getAsJsonObject().entrySet()) {
                    String key = en.getKey();
                    String path = name + ".char-map[" + key + "]";
                    if (key.isEmpty() || key.codePointCount(0, key.length()) != 1) {
                        issues.add(new Issue(path, "Key must be exactly one character; entry ignored.", 2));
                        continue;
                    }
                    String value = entryValue(path, en.getValue(), issues);
                    if (value != null) charMap.put(key.codePointAt(0), value);
                }
            }
        }

        Boolean useTranslit = bool(s, "use-translit", name, issues);
        Pattern pre = pattern(s, "pre-strip-pattern", name, false, issues);
        Pattern strip = pattern(s, "strip-pattern", name, true, issues);
        Boolean collapse = bool(s, "collapse-duplicates", name, issues);

        if (useTranslit == null || strip == null || collapse == null) return null;
        return new Stage(Collections.unmodifiableMap(charMap), useTranslit, pre, strip, collapse);
    }

    private static String[] parseTranslit(JsonObject obj, List<Issue> issues, List<String> warnings) {
        String[] table = new String[65536];
        int count = 0;
        for (Map.Entry<String, JsonElement> en : obj.entrySet()) {
            String key = en.getKey();
            String path = "father.translit[" + key + "]";
            if (key.length() != 1) {
                issues.add(new Issue(path, "Key must be exactly one character from the BMP; entry ignored.", 2));
                continue;
            }
            String value = entryValue(path, en.getValue(), issues);
            if (value == null) continue;
            table[key.charAt(0)] = value;
            count++;
        }
        if (count == 0) warnings.add("'father.translit' has no valid entries: non-Latin text will not be transliterated.");
        return table;
    }

    private static String entryValue(String path, JsonElement v, List<Issue> issues) {
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) {
            issues.add(new Issue(path, "Value must be a string; entry ignored.", 2));
            return null;
        }
        String s = v.getAsString();
        if (!VALUE_FORMAT.matcher(s).matches()) {
            issues.add(new Issue(path, "Value '" + s + "' is not allowed (max 8 chars of a-z, 0-9, space, '.', '_', '-'); entry ignored.", 2));
            return null;
        }
        return s;
    }

    private static JsonObject readRoot(String json, List<Issue> issues) {
        if (json != null && json.startsWith("\uFEFF")) json = json.substring(1);
        if (json == null || json.isBlank()) {
            issues.add(fatal(null, "File is empty."));
            return null;
        }
        if (json.length() > MAX_JSON_CHARS) {
            issues.add(fatal(null, "File is too large (limit " + MAX_JSON_CHARS + " characters)."));
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) {
                issues.add(fatal(null, "Root element must be a JSON object."));
                return null;
            }
            return el.getAsJsonObject();
        } catch (JsonParseException e) {
            issues.add(fatal(null, "Invalid JSON syntax: " + e.getMessage()));
            return null;
        }
    }

    private static JsonObject section(JsonObject parent, String name, String parentPath, List<Issue> issues) {
        String path = join(parentPath, name);
        JsonElement e = parent.get(name);
        if (e == null || e.isJsonNull()) {
            issues.add(fatal(path, "Mandatory section is missing."));
            return null;
        }
        if (!e.isJsonObject()) {
            issues.add(fatal(path, "Must be a JSON object."));
            return null;
        }
        return e.getAsJsonObject();
    }

    private static String string(JsonObject o, String key, String parentPath, List<Issue> issues) {
        String path = join(parentPath, key);
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            issues.add(fatal(path, "Missing mandatory text parameter."));
            return null;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            issues.add(fatal(path, "Must be a string."));
            return null;
        }
        return e.getAsString();
    }

    private static Boolean bool(JsonObject o, String key, String parentPath, List<Issue> issues) {
        String path = join(parentPath, key);
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
            issues.add(fatal(path, "Missing or not a boolean (true/false)."));
            return null;
        }
        return e.getAsBoolean();
    }

    private static Pattern pattern(JsonObject o, String key, String parentPath, boolean required, List<Issue> issues) {
        String path = join(parentPath, key);
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull()) {
            if (required) issues.add(fatal(path, "Missing mandatory regular expression."));
            return null;
        }
        String s = string(o, key, parentPath, issues);
        if (s == null) return null;
        if (s.isEmpty()) {
            if (required) issues.add(fatal(path, "Regular expression must not be empty."));
            return null;
        }
        try {
            return Pattern.compile(s);
        } catch (PatternSyntaxException ex) {
            issues.add(fatal(path, "Invalid regular expression (RE2 syntax): " + ex.getDescription()));
            return null;
        }
    }

    private static void warnUnknown(JsonObject o, Set<String> known, String path, List<String> warnings) {
        for (String key : o.keySet()) {
            if (!key.startsWith("_") && !known.contains(key)) {
                warnings.add("Unknown key '" + join(path, key) + "' is ignored.");
            }
        }
    }

    private static String join(String parent, String name) {
        return parent == null || parent.isEmpty() ? name : parent + "." + name;
    }

    private static Issue fatal(String path, String message) {
        return new Issue(path, message, 4);
    }

    private static boolean hasFatal(List<Issue> issues) {
        for (Issue i : issues) if (i.severity() >= 4) return true;
        return false;
    }
}
