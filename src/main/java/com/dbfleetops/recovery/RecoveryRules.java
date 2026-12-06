package com.dbfleetops.recovery;

import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.backup.domain.BusinessRule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.regex.Pattern;
import static org.springframework.util.Assert.state;

@Service
@Transactional
public class RecoveryRules {
    private static final Pattern SELECT = Pattern.compile("(?is)^SELECT\\s+COUNT\\s*\\(");
    private static final Pattern FORBIDDEN = Pattern.compile("(?is);|--|#|/\\*|\\b(INTO|OUTFILE|DUMPFILE|LOAD_FILE|SLEEP|BENCHMARK|GET_LOCK|RELEASE_LOCK|FOR\\s+UPDATE|LOCK\\s+IN)\\b");
    private final RecoveryRuleRepository rules;
    private final ManagedDatabaseRepository databases;
    private final ObjectMapper json;
    public RecoveryRules(RecoveryRuleRepository rules, ManagedDatabaseRepository databases, ObjectMapper json) {
        this.rules=rules; this.databases=databases; this.json=json;
    }
    public record Input(String id, String name, String query) {}
    public List<Input> list(Long db) {
        databases.findById(db).orElseThrow().requireActive();
        return rules.findByDatabaseIdOrderByIdAsc(db).stream().map(r->new Input(r.getId(),r.getName(),r.getQueryText())).toList();
    }
    static void validate(Input input) {
        state(input!=null && input.name()!=null && !input.name().isBlank() && input.name().length()<=120,"규칙 이름은 1~120자 필요");
        state(input.query()!=null && input.query().length()<=8000 && SELECT.matcher(input.query().strip()).find()
            && !FORBIDDEN.matcher(input.query()).find(),"SELECT COUNT(*) 단일 쿼리 필요. 주석, 세미콜론, 파일 접근 및 잠금 함수 사용 불가");
    }
    public List<Input> save(Long db,List<Input> inputs) {
        var previous=list(db);
        state(inputs!=null && inputs.size()<=20,"검증 규칙은 최대 20개");
        var ids=new HashSet<String>();
        var rows=new ArrayList<RecoveryRule>();
        for(var input:inputs) {
            validate(input);
            String id=input.id()==null || input.id().isBlank()?UUID.randomUUID().toString():input.id();
            state(ids.add(id),"중복 검증 규칙");
            if(input.id()!=null && !input.id().isBlank()) state(previous.stream().anyMatch(p->p.id().equals(id)),"다른 DB 또는 삭제된 규칙");
            rows.add(new RecoveryRule(id,db,input.name().strip(),input.query().strip()));
        }
        rules.deleteAll(rules.findByDatabaseIdOrderByIdAsc(db));
        rules.flush(); rules.saveAll(rows); rules.flush();
        return list(db);
    }
    public List<BusinessRule> snapshot(Long db) {
        return rules.findByDatabaseIdOrderByIdAsc(db).stream().map(r->new BusinessRule("custom:"+r.getId(),r.getName(),r.getQueryText(),5000L)).toList();
    }
    public boolean matches(Long db,JsonNode savedRules) {
        var saved=json.createArrayNode();
        for(var rule:savedRules) if(rule.path("code").asText().startsWith("custom:")) saved.add(rule);
        return snapshot(db).equals(json.convertValue(saved,new com.fasterxml.jackson.core.type.TypeReference<List<BusinessRule>>(){}));
    }
}
