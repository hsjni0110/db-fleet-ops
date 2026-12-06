package com.dbfleetops.health.investigation;

import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.infra.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import java.sql.Connection;
import java.time.*;
import java.util.*;

@Service
public class InvestigationService {
    private final ManagedDatabaseRepository databases;
    private final DatabaseCredentialRepository credentials;
    private final DiagnosticRecordRepository records;
    private final MySqlInvestigationReader reader;
    private final ObjectMapper json;
    public InvestigationService(ManagedDatabaseRepository databases, DatabaseCredentialRepository credentials,
                                DiagnosticRecordRepository records, MySqlInvestigationReader reader, ObjectMapper json) {
        this.databases=databases; this.credentials=credentials; this.records=records; this.reader=reader; this.json=json;
    }
    public record Observation(Long id, Long databaseId, Instant observedAt, Map<String, DiagnosticEvidence> evidence) {}
    private ManagedDatabase target(Long id) {
        var db=databases.findById(id).orElseThrow(() -> new IllegalArgumentException("DB를 찾을 수 없습니다."));
        db.requireActive();
        if(db.getEngine()!=DatabaseEngine.MYSQL) throw new IllegalArgumentException("MySQL 8 진단만 지원합니다.");
        return db;
    }
    private Connection connect(Long id) throws java.sql.SQLException {
        return reader.connect(target(id), credentials.findByDatabaseId(id).orElseThrow(() -> new IllegalArgumentException("DB 조회 자격 증명을 등록하세요.")));
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private <T> T decode(String payload, Class<T> type) {
        try { return json.readValue(payload,type); } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private Observation observation(DiagnosticRecord record) {
        try { return new Observation(record.getId(), record.getDatabaseId(), record.getObservedAt(),
                json.readValue(record.getPayload(), new TypeReference<Map<String,DiagnosticEvidence>>() {})); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    public Observation get(Long db, Long id) {
        var record=records.findById(id).filter(r -> r.getDatabaseId().equals(db) && r.getKind().equals("OBSERVATION"))
                .orElseThrow(() -> new IllegalArgumentException("선택한 DB의 관측을 찾을 수 없습니다."));
        return observation(record);
    }
    public List<Observation> history(Long db, Instant from, Instant to) {
        target(db);
        if (!from.isBefore(to) || Duration.between(from,to).toDays()>7) throw new IllegalArgumentException("조회 범위를 7일 이내로 선택하세요.");
        return records.findTop200ByDatabaseIdAndKindAndObservedAtBetweenOrderByObservedAtDesc(db,"OBSERVATION",from,to).stream().map(this::observation).toList();
    }
    public Observation capture(Long db) {
        Map<String,DiagnosticEvidence> evidence=new LinkedHashMap<>();
        try(var c=connect(db)) {
            evidence.put("identity",reader.query(c,"어느 DB 서버에서 관측했나?",MySqlInvestigationReader.IDENTITY));
            evidence.put("consumers",reader.query(c,"SQL 실행 이력을 수집하고 있나?",MySqlInvestigationReader.CONSUMERS));
            evidence.put("instruments",reader.query(c,"SQL 계측과 시간 측정이 켜져 있나?","SELECT NAME, ENABLED, TIMED FROM performance_schema.setup_instruments WHERE NAME LIKE 'statement/%'"));
            evidence.put("locks",reader.query(c,"누가 이 SQL을 막고 있나? 어떤 잠금을 기다리나?",MySqlInvestigationReader.LOCKS));
            evidence.put("transactions",reader.query(c,"트랜잭션이 언제 시작됐나?",MySqlInvestigationReader.TRANSACTIONS));
            for(String table:List.of("current","history","history_long")) {
                var item=reader.query(c,table.equals("current") ? "어떤 SQL이 실행 중인가?" : "이 세션이 직전에 무엇을 실행했나?",MySqlInvestigationReader.statements(table));
                item=statementEvidence(table,item,evidence.get("consumers"),evidence.get("instruments"));
                evidence.put(table,item);
            }
            evidence.put("digests",reader.query(c,"같은 SQL 패턴의 누적 통계는?",MySqlInvestigationReader.DIGESTS));
            // A same-connection timer anchor avoids treating TIMER_START as server uptime.
            evidence.put("clock",reader.query(c,"실행 시각을 어떻게 환산했나?","SELECT UTC_TIMESTAMP(6) AS wallTime, e.TIMER_START AS timerNow FROM performance_schema.events_statements_current e JOIN performance_schema.threads t ON t.THREAD_ID=e.THREAD_ID WHERE t.PROCESSLIST_ID=CONNECTION_ID()"));
        } catch(java.sql.SQLException e) {
            evidence.put("connection",DiagnosticEvidence.unavailable("DB에 연결할 수 있나?","ERROR","DB 연결과 조회 계정을 확인하세요. SQLState="+e.getSQLState()));
        }
        return observation(records.save(new DiagnosticRecord(db,"OBSERVATION",null,null,encode(evidence))));
    }
    static DiagnosticEvidence statementEvidence(String table,DiagnosticEvidence item,DiagnosticEvidence consumers,DiagnosticEvidence instruments) {
        if(!List.of("OK","EMPTY").contains(item.status())) return item;
        String status=item.status(), message=item.message();
        boolean disabled=consumers.rows().stream().anyMatch(r -> List.of("events_statements_"+table,"events_statements_current","global_instrumentation","thread_instrumentation").contains(r.get("NAME")) && Objects.equals(r.get("ENABLED"),"NO"));
        if(disabled || (!instruments.rows().isEmpty() && instruments.rows().stream().allMatch(r -> Objects.equals(r.get("ENABLED"),"NO")))) {
            status="DISABLED"; message="수집이 비활성입니다. 관리자가 Performance Schema 수집 설정을 확인해야 합니다. 남은 행은 이전 표본일 수 있습니다.";
        } else if(!consumers.status().equals("OK") || !instruments.status().equals("OK") || instruments.rows().stream().anyMatch(r -> Objects.equals(r.get("ENABLED"),"NO") || Objects.equals(r.get("TIMED"),"NO"))) {
            status="PARTIAL"; message="일부 SQL 계측·시간 측정이 꺼져 있거나 수집 설정을 확인할 수 없습니다. 수집 상태의 원본 설정을 확인하세요.";
        }
        return new DiagnosticEvidence(item.question(),status,message,item.observedAt(),item.sql(),item.parameters(),item.rows());
    }
    static String key(Map<String,Object> row) { return row.get("threadId")+":"+row.get("eventId"); }
    Map<String,Object> execution(Observation observation,String key) {
        return List.of("current","history","history_long").stream().map(observation.evidence()::get).filter(Objects::nonNull)
                .flatMap(e -> e.rows().stream()).filter(r -> key(r).equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("관측에서 선택한 실행을 찾을 수 없습니다."));
    }
    private boolean sameServer(Observation observation, DiagnosticEvidence identity) {
        var saved=observation.evidence().get("identity");
        if(saved==null || saved.rows().isEmpty() || identity.rows().isEmpty()) return false;
        var a=saved.rows().getFirst(); var b=identity.rows().getFirst();
        return Objects.equals(a.get("serverUuid"),b.get("serverUuid")) && a.get("bootAt")!=null && b.get("bootAt")!=null
                && Math.abs(Duration.between(Instant.parse(a.get("bootAt").toString()),Instant.parse(b.get("bootAt").toString())).toSeconds())<=2;
    }
    public List<DiagnosticEvidence> plans(Long db,Long id,String key) {
        get(db,id);
        return records.findByDatabaseIdAndKindAndParentIdAndRecordKeyOrderByObservedAtAsc(db,"PLAN",id,key).stream().map(r -> decode(r.getPayload(),DiagnosticEvidence.class)).toList();
    }
    public DiagnosticEvidence plan(Long db,Long id,String key,boolean estimate) {
        var observation=get(db,id); var execution=execution(observation,key);
        DiagnosticEvidence result;
        try(var c=connect(db)) {
            if(estimate) {
                String sql=DiagnosticSafety.explain((String)execution.get("sqlText"), Boolean.TRUE.equals(execution.get("truncated")) || "1".equals(String.valueOf(execution.get("truncated"))));
                Object schema=execution.get("schemaName");
                if(schema==null) throw new IllegalArgumentException("실행 당시 스키마가 없습니다. 예상 계획을 재현할 수 없습니다.");
                c.setCatalog(schema.toString());
                // MySQL rejects even EXPLAIN UPDATE in a READ ONLY transaction (1792).
                // All estimates first reject parentheses (including function calls/subqueries), comments,
                // placeholders and multiple statements. SELECT additionally gets server-enforced protection.
                boolean readOnlySelect=sql.regionMatches(true,8,"SELECT",0,6);
                if(readOnlySelect) try(var guard=c.createStatement()) { guard.execute("START TRANSACTION READ ONLY"); }
                try { result=reader.query(c,"현재 조건으로 다시 구한 예상 계획",sql); }
                finally { if(readOnlySelect) try(var guard=c.createStatement()) { guard.execute("ROLLBACK"); } }
            } else {
                String check="SELECT EVENT_ID AS eventId FROM performance_schema.events_statements_current WHERE THREAD_ID=? AND END_EVENT_ID IS NULL AND EVENT_ID=?";
                var identity=reader.query(c,"서버 재시작 여부 확인",MySqlInvestigationReader.IDENTITY);
                var before=reader.query(c,"선택한 SQL이 아직 실행 중인가?",check,execution.get("threadId"),execution.get("eventId"));
                if(!sameServer(observation,identity)) return DiagnosticEvidence.unavailable("현재 실행계획","UNAVAILABLE","서버 식별을 확인할 수 없거나 서버가 재시작했습니다. 새로 관측하세요.");
                if(!before.status().equals("OK")) return new DiagnosticEvidence(before.question(),before.status().equals("EMPTY")?"ENDED":before.status(),"선택한 실행이 종료됐거나 확인할 수 없습니다. 당시 기록 또는 예상 계획을 확인하세요.",before.observedAt(),before.sql(),before.parameters(),before.rows());
                if(execution.get("sessionId")==null) return DiagnosticEvidence.unavailable("현재 실행계획","ENDED","연결이 종료됐습니다.");
                long session=Long.parseLong(execution.get("sessionId").toString());
                result=reader.query(c,"현재 실행계획","EXPLAIN FOR CONNECTION "+session);
                var after=reader.query(c,"계획 조회 중 실행이 바뀌었나?",check,execution.get("threadId"),execution.get("eventId"));
                if(!after.status().equals("OK")) result=new DiagnosticEvidence(result.question(),"ENDED","조회 중 실행이 종료됐습니다. 계획을 해당 실행의 근거로 확정할 수 없습니다.",result.observedAt(),result.sql(),result.parameters(),result.rows());
            }
        } catch(IllegalArgumentException e) { result=DiagnosticEvidence.unavailable("예상 계획","UNAVAILABLE",e.getMessage()); }
        catch(java.sql.SQLException e) { result=DiagnosticEvidence.unavailable("실행계획","ERROR","연결 또는 스키마 조회 권한을 확인하세요. SQLState="+e.getSQLState()); }
        records.save(new DiagnosticRecord(db,"PLAN",id,key,encode(result)));
        return result;
    }
    public List<DiagnosticEvidence> savedIndexes(Long db, Long id, String key) {
        get(db,id);
        return records.findByDatabaseIdAndKindAndParentIdAndRecordKeyOrderByObservedAtAsc(db,"INDEXES",id,key).stream().map(r -> decode(r.getPayload(),DiagnosticEvidence.class)).toList();
    }
    public DiagnosticEvidence indexes(Long db,Long id,String key,String schema,String table) {
        var observation=get(db,id); var execution=execution(observation,key);
        final String requestedSchema=schema, requestedTable=table;
        boolean known=Objects.equals(requestedSchema,execution.get("schemaName")) && plans(db,id,key).stream().flatMap(p -> p.rows().stream()).anyMatch(r -> Objects.equals(r.get("table"),requestedTable));
        known |= observation.evidence().getOrDefault("locks",DiagnosticEvidence.unavailable("","","")).rows().stream().anyMatch(r -> Objects.equals(r.get("schemaName"),requestedSchema) && Objects.equals(r.get("tableName"),requestedTable));
        if(!known) throw new IllegalArgumentException("선택한 관측 또는 계획에서 확인한 테이블을 선택하세요.");
        if(known && plans(db,id,key).stream().flatMap(p -> p.rows().stream()).anyMatch(r -> Objects.equals(r.get("table"),requestedTable))) {
            var resolved=DiagnosticSafety.table((String)execution.get("sqlText"), (String)execution.get("schemaName"), table);
            if(resolved.isEmpty()) return DiagnosticEvidence.unavailable("인덱스 구성","UNAVAILABLE","별칭 또는 파생 테이블의 실제 스키마·테이블을 확정할 수 없습니다. SQL 원문을 확인하세요.");
            schema=resolved.get()[0]; table=resolved.get()[1];
        }
        DiagnosticEvidence result;
        try(var c=connect(db)) { result=reader.query(c,"이 테이블에 어떤 인덱스가 있나? (현재 구성)",MySqlInvestigationReader.INDEXES,schema,table); }
        catch(java.sql.SQLException e) { result=DiagnosticEvidence.unavailable("인덱스 구성","ERROR","DB 연결과 조회 권한을 확인하세요."); }
        records.save(new DiagnosticRecord(db,"INDEXES",id,key,encode(result)));
        return result;
    }
    public record RequestTrace(String requestId,String traceId,String serverUuid,long threadId,long sessionId,
                               Instant connectionAcquiredAt,Instant connectionReleasedAt,List<TraceSpan> spans) {}
    public record TraceSpan(String name,Instant startedAt,Instant endedAt,String detail) {}
    public RequestTrace addTrace(Long db,RequestTrace trace) {
        target(db);
        if(trace.requestId()==null || trace.requestId().isBlank() || trace.requestId().length()>200 || trace.serverUuid()==null
                || trace.threadId()<=0 || trace.sessionId()<=0 || trace.connectionAcquiredAt()==null || trace.connectionReleasedAt()==null
                || !trace.connectionAcquiredAt().isBefore(trace.connectionReleasedAt()) || trace.spans()==null || trace.spans().size()>100)
            throw new IllegalArgumentException("요청 ID, 서버 UUID, 내부 스레드, 세션, 연결 사용 구간과 최대 100개 구간이 필요합니다.");
        for(var span:trace.spans()) if(span.name()==null || span.startedAt()==null || span.endedAt()==null || span.endedAt().isBefore(span.startedAt()) || (span.detail()!=null && span.detail().length()>2000)) throw new IllegalArgumentException("로그 구간의 이름과 시각을 확인하세요.");
        var record=new DiagnosticRecord(db,"TRACE",null,trace.requestId(),encode(trace));
        record.indexTrace(trace.threadId(),trace.serverUuid());
        records.save(record);
        return trace;
    }
    private List<RequestTrace> storedTraces(Long db,Observation observation) {
        var identity=observation.evidence().get("identity");
        if(identity==null || identity.rows().isEmpty()) return List.of();
        var threads=List.of("current","history","history_long","transactions").stream().map(observation.evidence()::get)
                .filter(Objects::nonNull).flatMap(e -> e.rows().stream()).filter(r -> r.get("threadId")!=null)
                .map(r -> Long.valueOf(r.get("threadId").toString())).distinct().toList();
        var allThreads=new ArrayList<>(threads);
        observation.evidence().getOrDefault("locks",DiagnosticEvidence.unavailable("","","")).rows().stream()
                .filter(r -> r.get("blockingThreadId")!=null).forEach(r -> allThreads.add(Long.valueOf(r.get("blockingThreadId").toString())));
        if(allThreads.isEmpty()) return List.of();
        return records.findTracesForThreads(db,String.valueOf(identity.rows().getFirst().get("serverUuid")),allThreads).stream()
                .map(r -> decode(r.getPayload(),RequestTrace.class)).toList();
    }
    public List<String> requestMatches(Long db,Long id,String request) {
        var observation=get(db,id); var stored=storedTraces(db,observation);
        if(request.isBlank() || request.length()>200) throw new IllegalArgumentException("요청 ID 또는 trace ID를 200자 이내로 입력하세요.");
        return List.of("current","history","history_long").stream().map(observation.evidence()::get).filter(Objects::nonNull)
                .flatMap(e -> e.rows().stream()).filter(r -> r.get("sessionId")!=null)
                .filter(r -> correlate(observation,Long.parseLong(r.get("threadId").toString()),Long.parseLong(r.get("sessionId").toString()),key(r),null,stored).stream()
                        .anyMatch(t -> t.requestId().contains(request) || (t.traceId()!=null && t.traceId().contains(request))))
                .map(InvestigationService::key).distinct().toList();
    }
    public List<RequestTrace> traces(Long db,Long id,long thread,long session,String executionKey,String transactionId) {
        var observation=get(db,id);
        return correlate(observation,thread,session,executionKey,transactionId,storedTraces(db,observation));
    }
    private List<RequestTrace> correlate(Observation observation,long thread,long session,String executionKey,String transactionId,List<RequestTrace> stored) {
        var identity=observation.evidence().get("identity");
        if(identity==null || identity.rows().isEmpty()) return List.of();
        boolean known=List.of("current","history","history_long","transactions").stream().map(observation.evidence()::get).filter(Objects::nonNull).flatMap(e -> e.rows().stream())
                .anyMatch(r -> String.valueOf(r.get("threadId")).equals(String.valueOf(thread)) && String.valueOf(r.get("sessionId")).equals(String.valueOf(session)));
        var lockEvidence=observation.evidence().getOrDefault("locks",DiagnosticEvidence.unavailable("","",""));
        var matchingLocks=lockEvidence.rows().stream().filter(r -> transactionId!=null && transactionId.equals(String.valueOf(r.get("blockingTransactionId")))
                && String.valueOf(r.get("blockingThreadId")).equals(String.valueOf(thread)) && String.valueOf(r.get("blockingSessionId")).equals(String.valueOf(session))).toList();
        known |= !matchingLocks.isEmpty();
        if(!known) return List.of();
        String uuid=String.valueOf(identity.rows().getFirst().get("serverUuid"));
        // A trace is eligible only when its lease overlaps an observed execution or open transaction.
        List<Instant[]> windows=new ArrayList<>();
        if(executionKey==null) matchingLocks.stream().filter(r -> r.get("transactionStartedAt")!=null)
                .forEach(r -> windows.add(new Instant[]{Instant.parse(r.get("transactionStartedAt").toString()),lockEvidence.observedAt()}));
        var clock=observation.evidence().get("clock");
        if(executionKey!=null && clock!=null && !clock.rows().isEmpty() && clock.rows().getFirst().get("timerNow")!=null) {
            var anchor=clock.rows().getFirst();
            Instant wall=Instant.parse(anchor.get("wallTime").toString());
            double timer=Double.parseDouble(anchor.get("timerNow").toString());
            List.of("current","history","history_long").stream().map(observation.evidence()::get).filter(Objects::nonNull).flatMap(e -> e.rows().stream())
                    .filter(r -> (executionKey==null || key(r).equals(executionKey)) && String.valueOf(r.get("threadId")).equals(String.valueOf(thread)) && r.get("timerStart")!=null && r.get("timerEnd")!=null)
                    .forEach(r -> windows.add(new Instant[]{wall.plusNanos((long)((Double.parseDouble(r.get("timerStart").toString())-timer)/1000)),wall.plusNanos((long)((Double.parseDouble(r.get("timerEnd").toString())-timer)/1000))}));
        }
        Instant boot=Instant.parse(identity.rows().getFirst().get("bootAt").toString());
        return stored.stream()
                .filter(t -> !t.connectionAcquiredAt().isBefore(boot))
                .filter(t -> t.threadId()==thread && t.sessionId()==session && t.serverUuid().equals(uuid))
                .filter(t -> windows.stream().anyMatch(w -> t.connectionAcquiredAt().isBefore(w[1]) && w[0].isBefore(t.connectionReleasedAt()))).toList();
    }
}
