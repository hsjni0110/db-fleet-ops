package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.backup.domain.BusinessRule;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@Transactional
public class RecoveryRules {
    private static final String CUSTOM_RULE_PREFIX = "custom:";
    private static final int MAX_RULE_NAME_LENGTH = 120;
    private static final int MAX_QUERY_LENGTH = 8000;
    private static final int MAX_RULES = 20;
    private static final long RULE_TIMEOUT_MILLIS = 5000L;
    private static final Pattern SELECT = Pattern.compile("(?is)^SELECT\\s+COUNT\\s*\\(");
    private static final Pattern FORBIDDEN =
            Pattern.compile(
                    "(?is);|--|#|/\\*|\\b(INTO|OUTFILE|DUMPFILE|LOAD_FILE|SLEEP|BENCHMARK|GET_LOCK|RELEASE_LOCK|FOR\\s+UPDATE|LOCK\\s+IN)\\b");
    private final RecoveryRuleRepository rules;
    private final ManagedDatabaseRepository databases;
    private final ObjectMapper json;

    public RecoveryRules(
            RecoveryRuleRepository rules, ManagedDatabaseRepository databases, ObjectMapper json) {
        this.rules = rules;
        this.databases = databases;
        this.json = json;
    }

    /** 이름을 지정한 건수 조회 쿼리입니다. ID를 생략하면 규칙 목록을 교체할 때 새 규칙으로 생성합니다. */
    public record Input(String id, String name, String query) {}

    /** DB가 활성 상태인지 확인한 뒤 정렬된 사용자 정의 규칙을 반환합니다. */
    public List<Input> list(Long databaseId) {
        databases.findById(databaseId).orElseThrow().requireActive();
        return rules.findByDatabaseIdOrderByIdAsc(databaseId).stream()
                .map(r -> new Input(r.getId(), r.getName(), r.getQueryText()))
                .toList();
    }

    static void validate(Input input) {
        state(
                input != null
                        && input.name() != null
                        && !input.name().isBlank()
                        && input.name().length() <= MAX_RULE_NAME_LENGTH,
                "규칙 이름은 1~120자 필요");
        state(
                input.query() != null
                        && input.query().length() <= MAX_QUERY_LENGTH
                        && SELECT.matcher(input.query().strip()).find()
                        && !FORBIDDEN.matcher(input.query()).find(),
                "SELECT COUNT(*) 단일 쿼리 필요. 주석, 세미콜론, 파일 접근 및 잠금 함수 사용 불가");
    }

    /** 사용자 정의 규칙을 하나의 트랜잭션으로 교체합니다. 기존 규칙 ID는 해당 DB에 속해야 합니다. */
    public List<Input> save(Long databaseId, List<Input> inputs) {
        var previous = list(databaseId);
        state(inputs != null && inputs.size() <= MAX_RULES, "검증 규칙은 최대 20개");
        var ids = new HashSet<String>();
        var rows = new ArrayList<RecoveryRule>();
        for (var input : inputs) {
            validate(input);
            String id =
                    input.id() == null || input.id().isBlank()
                            ? UUID.randomUUID().toString()
                            : input.id();
            state(ids.add(id), "중복 검증 규칙");
            if (input.id() != null && !input.id().isBlank())
                state(previous.stream().anyMatch(p -> p.id().equals(id)), "다른 DB 또는 삭제된 규칙");
            rows.add(new RecoveryRule(id, databaseId, input.name().strip(), input.query().strip()));
        }
        rules.deleteAll(rules.findByDatabaseIdOrderByIdAsc(databaseId));
        rules.flush();
        rules.saveAll(rows);
        rules.flush();
        return list(databaseId);
    }

    /** 복구 검증에 사용할 현재 사용자 정의 규칙과 쿼리 제한 시간을 함께 가져옵니다. */
    public List<BusinessRule> snapshot(Long databaseId) {
        return rules.findByDatabaseIdOrderByIdAsc(databaseId).stream()
                .map(
                        r ->
                                new BusinessRule(
                                        CUSTOM_RULE_PREFIX + r.getId(),
                                        r.getName(),
                                        r.getQueryText(),
                                        RULE_TIMEOUT_MILLIS))
                .toList();
    }

    /** 저장된 사용자 정의 규칙이 DB의 현재 규칙과 여전히 일치하는지 확인합니다. */
    public boolean matches(Long databaseId, JsonNode savedRules) {
        var saved = json.createArrayNode();
        for (var rule : savedRules)
            if (rule.path("code").asText().startsWith(CUSTOM_RULE_PREFIX)) saved.add(rule);
        return snapshot(databaseId)
                .equals(
                        json.convertValue(
                                saved,
                                new com.fasterxml.jackson.core.type.TypeReference<
                                        List<BusinessRule>>() {}));
    }
}
