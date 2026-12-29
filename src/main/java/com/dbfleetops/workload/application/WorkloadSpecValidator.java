package com.dbfleetops.workload.application;

import com.dbfleetops.workload.domain.WorkloadRun.Kind;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/** Runner와 별개로 HTTP 경계에서 입력 크기·부하 상한·시스템 DB 선택을 검사합니다. */
public final class WorkloadSpecValidator {
    private static final Set<String> SYSTEM_DATABASES =
            Set.of("mysql", "sys", "information_schema", "performance_schema");
    private static final Set<String> FIELDS =
            Set.of(
                    "operation",
                    "query",
                    "target",
                    "replicaInstanceId",
                    "replicaServerUuid",
                    "queryTimeoutSeconds",
                    "databaseName",
                    "tableName",
                    "fingerprint",
                    "rules",
                    "foreignKeyRules",
                    "options");

    private WorkloadSpecValidator() {}

    public static void validate(JsonNode spec, Kind kind) {
        if (spec == null || !spec.isObject() || spec.toString().length() > 131072)
            throw invalid("실행 명세가 없거나 너무 큽니다.");
        spec.fieldNames()
                .forEachRemaining(
                        key -> {
                            if (!FIELDS.contains(key)) throw invalid("지원하지 않는 명세 필드: " + key);
                        });
        String operation = spec.path("operation").asText("INSERT");
        if (!Set.of("INSERT", "SELECT").contains(operation)) throw invalid("지원하지 않는 실행 유형");
        boolean read = operation.equals("SELECT");
        if (read) {
            String target = spec.path("target").asText();
            if (!Set.of("WRITE_ENDPOINT", "READ_ENDPOINT", "REPLICA").contains(target))
                throw invalid("조회 접속 대상을 선택하세요.");
            if (target.equals("REPLICA")) {
                uuid(spec, "replicaInstanceId");
                uuid(spec, "replicaServerUuid");
            }
        }
        String database = identifier(spec, "databaseName", kind != Kind.INSPECT);
        if (SYSTEM_DATABASES.contains(database.toLowerCase(java.util.Locale.ROOT)))
            throw invalid("시스템 DB는 모의 테스트 대상이 아닙니다.");
        identifier(spec, "tableName", !read && kind != Kind.INSPECT);
        if (kind == Kind.INSPECT) return;
        if (read) {
            var query = spec.path("query");
            if (!query.isTextual()
                    || query.asText().isBlank()
                    || query.asText().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                            > 65536) throw invalid("SELECT는 1~65536바이트여야 합니다.");
            bounded(spec, "queryTimeoutSeconds", 1, 30);
        }
        if (!read
                && (!spec.path("fingerprint").isTextual()
                        || spec.path("fingerprint").asText().isBlank()))
            throw invalid("스키마 조회 결과가 필요합니다.");
        if (!read && (!spec.path("rules").isArray() || spec.path("rules").size() > 256))
            throw invalid("컬럼 생성 규칙이 필요합니다.");
        var options = spec.path("options");
        bounded(options, "concurrency", 1, 32);
        bounded(options, "tps", 1, 5000);
        bounded(options, "durationSeconds", 1, 300);
        bounded(options, "rowsPerTransaction", 1, 100);
        if (!options.path("seed").isIntegralNumber() || !options.path("seed").canConvertToLong())
            throw invalid("정수 random seed가 필요합니다.");
    }

    private static void uuid(JsonNode spec, String field) {
        var value = spec.path(field);
        if (!value.isTextual()) throw invalid(field + "가 필요합니다.");
        try {
            if (!java.util.UUID.fromString(value.asText()).toString().equals(value.asText()))
                throw invalid(field + " 형식 오류");
        } catch (IllegalArgumentException error) {
            throw invalid(field + " 형식 오류");
        }
    }

    private static String identifier(JsonNode spec, String name, boolean required) {
        var value = spec.path(name);
        if (value.isMissingNode() && !required) return "";
        if (!value.isTextual()
                || value.asText().length() > 64
                || value.asText().contains("\u0000")
                || required && value.asText().isBlank())
            throw invalid("유효한 " + name + " 값이 필요합니다.");
        return value.asText();
    }

    private static void bounded(JsonNode options, String field, int min, int max) {
        var value = options.path(field);
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < min
                || value.intValue() > max)
            throw invalid(field + " 범위는 " + min + "~" + max + "입니다.");
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException(reason);
    }
}
