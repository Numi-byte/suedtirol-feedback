package it.bz.sta.feedback.portal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The portal's stop search: every whitespace-separated term (max 10, 200 chars)
 * must match at least one name/municipality/code column, case-insensitively.
 */
final class StopSearch {
    static final List<String> COLUMNS = List.of("name_de", "name_it", "name_en", "municipality_de", "municipality_it", "municipality", "stop_code");

    private StopSearch() {}

    record Clause(String sql, List<Object> args) {}

    static Clause of(String search, String alias) {
        if (search == null) return new Clause("true", List.of());
        String trimmed = search.trim();
        if (trimmed.length() > 200) trimmed = trimmed.substring(0, 200);
        List<String> terms = Arrays.stream(trimmed.split("\\s+")).filter(t -> !t.isEmpty()).limit(10).toList();
        if (terms.isEmpty()) return new Clause("true", List.of());
        List<String> parts = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (String term : terms) {
            String pattern = "%" + term.replaceAll("([\\\\%_])", "\\\\$1") + "%";
            List<String> ors = new ArrayList<>();
            for (String column : COLUMNS) {
                ors.add("coalesce(" + alias + "." + column + ", '') ilike ?");
                args.add(pattern);
            }
            parts.add("(" + String.join(" or ", ors) + ")");
        }
        return new Clause("(" + String.join(" and ", parts) + ")", args);
    }
}
