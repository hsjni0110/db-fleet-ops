package com.dbfleetops.health.investigation;

import java.time.Instant;
import java.util.Locale;

final class DiagnosticSafety {
    private static final int MAX_EXPLAIN_SQL_LENGTH = 65_535;

    private DiagnosticSafety() {}

    static String explain(String sql, boolean truncated) {
        if (sql == null || truncated || sql.length() > MAX_EXPLAIN_SQL_LENGTH)
            throw new IllegalArgumentException("SQL 원문이 없거나 잘렸습니다. 완전한 SQL과 바인딩 값이 필요합니다.");
        String normalized = sql.strip().toUpperCase(Locale.ROOT);
        // 안전을 위해 보수적으로 제한합니다. 거부된 SQL도 실행 통계에서는 확인할 수 있습니다.
        if (!normalized.matches("(?s)^(SELECT|UPDATE|DELETE|INSERT|REPLACE)\\s+.*")
                || sql.contains(";")
                || sql.contains("?")
                || sql.contains("/*")
                || sql.contains("--")
                || sql.contains("(")
                || sql.contains(")")
                || sql.contains("#")
                || normalized.matches(
                        "(?s).*\\b(INTO\\s+(OUTFILE|DUMPFILE)|LOAD_FILE|SLEEP|BENCHMARK)\\b.*"))
            throw new IllegalArgumentException("안전하게 재현할 수 없는 SQL입니다. 단일 SQL 원문과 바인딩 값을 확인하세요.");
        return "EXPLAIN " + sql.strip();
    }

    static java.util.Optional<String[]> table(String sql, String defaultSchema, String planTable) {
        if (sql == null
                || planTable == null
                || sql.contains("/*")
                || sql.contains("--")
                || sql.contains("#")) return java.util.Optional.empty();
        String identifier = "(?:`[^`]+`|[A-Za-z_][A-Za-z0-9_$]*)";
        var pattern =
                java.util.regex.Pattern.compile(
                        "(?i)\\b(?:FROM|JOIN|UPDATE|INTO)\\s+("
                                + identifier
                                + ")(?:\\s*\\.\\s*("
                                + identifier
                                + "))?(?:\\s+(?:AS\\s+)?("
                                + identifier
                                + "))?");
        var matcher = pattern.matcher(maskLiterals(sql));
        java.util.List<String[]> matches = new java.util.ArrayList<>();
        while (matcher.find()) {
            String first = matcher.group(1).replace("`", "");
            String physical = matcher.group(2) == null ? first : matcher.group(2).replace("`", "");
            String schema = matcher.group(2) == null ? defaultSchema : first;
            String alias = matcher.group(3) == null ? physical : matcher.group(3).replace("`", "");
            if (schema != null && (planTable.equals(physical) || planTable.equals(alias)))
                matches.add(new String[] {schema, physical});
        }
        return matches.size() == 1
                ? java.util.Optional.of(matches.getFirst())
                : java.util.Optional.empty();
    }

    private static String maskLiterals(String sql) {
        StringBuilder masked = new StringBuilder(sql);
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote == 0) {
                if (c == '\'' || c == '"') {
                    quote = c;
                    masked.setCharAt(i, ' ');
                }
            } else {
                masked.setCharAt(i, ' ');
                if (c == '\\' && i + 1 < sql.length()) masked.setCharAt(++i, ' ');
                else if (c == quote) {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == quote)
                        masked.setCharAt(++i, ' ');
                    else quote = 0;
                }
            }
        }
        return masked.toString();
    }

    static boolean overlaps(
            String firstStart, String firstEnd, String secondStart, String secondEnd) {
        return Instant.parse(firstStart).isBefore(Instant.parse(secondEnd))
                && Instant.parse(secondStart).isBefore(Instant.parse(firstEnd));
    }
}
