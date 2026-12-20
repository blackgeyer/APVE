package org.blackgeyer.apve.engine;

public class TextNormalizer {

    private static volatile NormalizationTable table;

    public static void setTable(NormalizationTable newTable) {
        if (newTable != null) table = newTable;
    }

    public static NormalizationTable getTable() {
        NormalizationTable t = table;
        if (t == null) {
            synchronized (TextNormalizer.class) {
                t = table;
                if (t == null) {
                    t = NormalizationTable.loadBundled();
                    table = t;
                }
            }
        }
        return t;
    }

    public record NormalizedResult(
            String smartText,
            String rudeText,
            String despondentText,
            String domainText
    ) {}

    public static NormalizedResult process(String rawText) {
        NormalizationTable t = getTable(); 
        return new NormalizedResult(
                t.smart(rawText),
                t.rude(rawText),
                t.despondent(rawText),
                t.domain(rawText)
        );
    }

    public static class SmartBrother {
        public static String normalize(String input) {
            return getTable().smart(input);
        }
    }

    public static class RudeBrother {
        public static String normalize(String input) {
            return getTable().rude(input);
        }
    }

    public static class DespondentBrother {
        public static String normalize(String input) {
            return getTable().despondent(input);
        }
    }

    public static String normalizeForDomain(String input) {
        return getTable().domain(input);
    }

    public static String removeSpaces(String normalized) {
        return normalized == null ? "" : normalized.replace(" ", "");
    }

    public static int[] createSpaceMapping(String normalized) {
        if (normalized == null) return new int[0];
        int[] map = new int[normalized.replace(" ", "").length()];
        int compIdx = 0;
        for (int i = 0; i < normalized.length(); i++) {
            if (normalized.charAt(i) != ' ') {
                map[compIdx++] = i;
            }
        }
        return map;
    }

    public static String normalize(String input) {
        return SmartBrother.normalize(input);
    }
}