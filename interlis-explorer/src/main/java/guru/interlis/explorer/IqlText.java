package guru.interlis.explorer;

import guru.interlis.model.calculation.CanonicalWeights;

import java.util.Map;
import java.util.TreeMap;

/** Render only the exceptional weights. Each replacement has weight one per ASCII character. */
final class IqlText {
    private IqlText() {}

    private static final Map<Integer, String> PATTERNS = patterns();

    private static Map<Integer, String> patterns() {
        var ranges = new TreeMap<Integer, StringBuilder>();
        for (int start = 0; start <= Character.MAX_CODE_POINT;) {
            int weight = CanonicalWeights.weight(start);
            int end = start;
            while (end < Character.MAX_CODE_POINT && CanonicalWeights.weight(end + 1) == weight) end++;
            if (weight != 1) {
                var pattern = ranges.computeIfAbsent(weight, ignored -> new StringBuilder("["));
                pattern.appendCodePoint(start);
                if (end != start) pattern.append('-').appendCodePoint(end);
            }
            start = end + 1;
        }
        var patterns = new TreeMap<Integer, String>();
        ranges.forEach((weight, range) -> patterns.put(weight, range.append(']').toString()));
        return patterns;
    }

    static String length(String input) {
        String adjusted = "v";
        for (var entry : PATTERNS.entrySet()) {
            adjusted = "regexp_replace(" + adjusted + ", '" + entry.getValue() + "', '"
                    + "x".repeat(entry.getKey()) + "', 'g')";
        }
        return "list_transform([" + input + "], lambda v: nullif(CASE WHEN strlen(v) = length(v) "
                + "THEN length(v) ELSE length(" + adjusted + ") END, 0)::VARCHAR)[1]";
    }

    static String trim(String input) {
        return "list_transform([trim(" + input + ", ' ')], lambda v: CASE WHEN NOT regexp_full_match(v, '"
                + PATTERNS.get(0) + "*') THEN v END)[1]";
    }
}
