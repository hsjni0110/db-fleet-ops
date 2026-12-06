package com.dbfleetops.recovery;

import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.database.domain.DatabaseEngine;
import com.dbfleetops.operation.shared.application.required.AgentReader;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.*;
import java.util.*;
import static org.springframework.util.Assert.state;

@Service
@Transactional
public class RecoveryService implements RecoveryCommands {
    private final RecoveryRunRepository runs;
    private final RecoveryWorkRepository works;
    private final ManagedDatabaseRepository databases;
    private final AgentReader agents;
    private final JobStore jobs;
    private final ObjectMapper json;
    private final Clock clock;
    private final RecoveryBackupSource backups;
    public RecoveryService(RecoveryRunRepository runs,RecoveryWorkRepository works,
            ManagedDatabaseRepository databases,AgentReader agents,JobStore jobs,ObjectMapper json,Clock clock,RecoveryBackupSource backups) {
        this.runs=runs;this.works=works;this.databases=databases;this.agents=agents;this.jobs=jobs;this.json=json;this.clock=clock;this.backups=backups;
    }
    private ObjectNode request(Long databaseId,String action) {
        var db=databases.findById(databaseId).orElseThrow(()->new IllegalArgumentException("DB 미등록"));
        db.requireActive();
        state(db.getEngine()==DatabaseEngine.MYSQL,"MySQL 복구 전용");
        return json.createObjectNode().put("databaseId",databaseId).put("schema",db.getDatabaseName())
                .put("databaseName",db.getName()).put("host",db.getHost()).put("port",db.getPort()).put("action",action);
    }
    private Long agent(Long db) {
        var id=databases.findById(db).orElseThrow().getAssignedAgentId();
        state(id!=null && agents.findAgent(id).map(a->a.online()).orElse(false),"DB 배정 Agent ONLINE 상태 필요");
        return id;
    }
    private RecoveryWork enqueue(Long db,Long agent,Long run,String action,ObjectNode input) {
        var work=works.save(new RecoveryWork(db,agent,run,action,input.toString()));
        var job=jobs.save(OperationJob.create(JobType.RECOVERY,db,"recovery",UUID.randomUUID().toString(),
                "{\"recoveryWorkId\":"+work.getId()+"}",LocalDateTime.now(clock)));
        work.attach(job.getId()); return work;
    }
    public JsonNode catalog(Long db) {
        var assigned=agent(db);var req=request(db,"catalog");req.set("backup",backups.latest(db,assigned));
        return view(enqueue(db,assigned,null,"catalog",req));
    }
    public record PlanRequest(String purpose,String incidentAt,String requestId,String approvalToken,List<String> excludedTransactions) {
        public PlanRequest(String purpose,String incidentAt,String requestId,String approvalToken) { this(purpose,incidentAt,requestId,approvalToken,List.of()); }
    }
    public JsonNode preview(Long db,PlanRequest input) {
        state(input!=null && input.purpose()!=null && List.of("INSPECT","CORRECT_CURRENT","RESUME_SERVICE").contains(input.purpose()),"복구 목적 필수");
        state(input.incidentAt()!=null,"복구 시각 필수");
        var req=request(db,"plan").put("purpose",input.purpose()).put("incidentAt",input.incidentAt()).put("requestId","");
        req.set("excludedTransactions",json.valueToTree(input.excludedTransactions()==null?List.of():input.excludedTransactions()));
        req.set("backup",backups.latest(db,agent(db)));
        return view(enqueue(db,agent(db),null,"plan",req));
    }
    public JsonNode preparation(Long db,Long id) {
        var work=works.findById(id).filter(w->w.getDatabaseId().equals(db) && w.getRunId()==null).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        reconcile(work); return view(work);
    }
    private JsonNode view(RecoveryWork work) {
        var result=json.createObjectNode().put("preparationId",work.getId()).put("status",work.getStatus());
        if(work.getMessage()!=null) result.put("message",work.getMessage());
        if(work.getResultJson()!=null) {
            var data=read(work.getResultJson());
            if(work.getAction().equals("plan")) ((ObjectNode)data).put("approvalToken",work.getToken());
            result.set("result",data);
        }
        return result;
    }
    public RecoveryRun create(Long db,PlanRequest input) {
        state(input!=null && input.approvalToken()!=null && !input.approvalToken().isBlank(),"계획 분석 결과 토큰 필수");
        var work=works.findByToken(input.approvalToken()).orElseThrow(()->new IllegalStateException("계획 분석 결과 미확인"));
        state(work.getDatabaseId().equals(db) && work.getAction().equals("plan") && work.getStatus().equals("SUCCEEDED"),"DB·복구 계획 불일치");
        state(bindingMatches(work),"DB 연결 또는 검증 규칙 변경 · 계획 재생성 필요");
        var plan=read(work.getResultJson());
        state(plan.path("excludedTransactions").equals(json.valueToTree(input.excludedTransactions()==null?List.of():input.excludedTransactions())),"제외 트랜잭션 변경 · 계획 재생성 필요");
        state(plan.path("purpose").asText().equals(input.purpose()) && plan.path("incidentAt").asText().equals(input.incidentAt())
                && plan.path("requestId").asText().equals(input.requestId()==null?"":input.requestId()),"복구 계획 변경 · 계획 재생성 필요");
        state(plan.path("blockers").isArray() && plan.path("blockers").isEmpty(),"트랜잭션 판단 필요");
        var run=new RecoveryRun(db,input.purpose(),plan.toString(),json.convertValue(plan.path("expectations"),new TypeReference<Map<String,String>>(){}));
        run.bindAgent(work.getAgentId()); return runs.save(run);
    }
    private RecoveryRun load(Long db,Long id) {
        return runs.findLockedById(id).filter(r->r.getDatabaseId().equals(db)).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"DB·복구 작업 불일치"));
    }
    public RecoveryRun get(Long db,Long id) {
        var run=load(db,id);
        if(run.getJobId()!=null) works.findByJobId(run.getJobId()).ifPresent(work->{
            reconcile(work);
            if(!run.running() && !bindingMatches(work)) run.invalidate("DB 연결 또는 검증 규칙 변경 · 계획 재생성 필요");
        });
        if(run.getAgentId()==null && !run.getStatus().equals("STALE")) run.invalidate("이전 실행 경로 · 계획 재생성 필요");
        return run;
    }
    public List<RecoveryRun> history(Long db) {
        request(db,"history");
        return runs.findTop30ByDatabaseIdOrderByCreatedAtDesc(db).stream().map(r->get(db,r.getId())).toList();
    }
    private void reconcile(RecoveryWork work) {
        if(!work.getStatus().equals("PENDING")) return;
        jobs.findById(work.getJobId()).ifPresent(job->{
            if(List.of(JobStatus.FAILED,JobStatus.TIMED_OUT,JobStatus.CANCELLED).contains(job.getStatus())) {
                String message="Agent Task 실패 · 실행 상태·연결 확인 필요";
                work.failed(message);
                if(work.getRunId()!=null) {
                    var run=load(work.getDatabaseId(),work.getRunId());
                    if(Objects.equals(run.getJobId(),work.getJobId()) && run.running()) run.fail(message);
                }
            }
        });
    }
    private void requireBinding(RecoveryRun run) {
        state(run.getAgentId()!=null && Objects.equals(agent(run.getDatabaseId()),run.getAgentId()),"DB 배정 Agent 변경 · 계획 재생성 필요");
    }
    private RecoveryRun queue(RecoveryRun run,String action) {
        var req=request(run.getDatabaseId(),action).put("candidateId",run.getCandidateId());
        req.set("plan",read(run.getPlanJson()));
        req.set("backup",read(run.getPlanJson()).path("backupSource"));
        var work=enqueue(run.getDatabaseId(),run.getAgentId(),run.getId(),action,req);
        run.attachJob(work.getJobId()); return run;
    }
    public RecoveryRun execute(Long db,Long id,boolean retry) {
        var run=get(db,id); requireBinding(run);
        if(run.running()) return run;
        if(retry) run.rebuild(); else run.start();
        return queue(run,"restore");
    }
    public RecoveryRun reverify(Long db,Long id) {
        var run=get(db,id); requireBinding(run); run.reverify(); return queue(run,"verify");
    }
    public RecoveryRun approve(Long db,Long id) {
        var run=get(db,id); requireBinding(run);
        state(run.getPurpose().equals("RESUME_SERVICE"),"전환 승인 대상 아님");
        run.beginApproval(); return queue(run,"verify");
    }
    public void switchService(Long db,Long id) {
        var run=get(db,id);
        state(run.getStatus().equals("APPROVED"),"전환 차단 · 현재 인스턴스 검증·승인 필요");
        throw new ResponseStatusException(HttpStatus.CONFLICT,"전환 차단 · 서비스 라우팅 미연동");
    }
    @Override public Command start(Long jobId) {
        var work=works.findByJobId(jobId).orElseThrow();
        state(work.getStatus().equals("PENDING"),"복구 작업 종료 상태");
        state(bindingMatches(work),"DB 연결 또는 검증 규칙 변경");
        return new Command(work.getAgentId(),work.getAction(),work.getRequestJson());
    }
    @Override public Outcome complete(Long jobId,String action,String resultJson) {
        var work=works.findByJobId(jobId).orElseThrow();
        state(work.getStatus().equals("PENDING"),"복구 결과 중복 반영 차단");
        var response=read(resultJson);
        if(work.getRunId()==null) {
            state(action.equals(work.getAction()),"복구 분석 Task 불일치");
            if(response.hasNonNull("error")) { work.failed(response.path("error").asText());return new Outcome(null,false,work.getMessage()); }
            work.completed(resultJson); return new Outcome(null,true,"복구 분석 완료");
        }
        var run=load(work.getDatabaseId(),work.getRunId());
        state(Objects.equals(run.getJobId(),jobId),"이전 복구 Job 결과 차단");
        if(response.hasNonNull("error")) {
            if(response.path("invalidated").asBoolean()) run.invalidate(response.path("error").asText());
            else run.fail(response.path("error").asText());
            work.failed(run.getSummary()); return new Outcome(null,false,run.getSummary());
        }
        if(!bindingMatches(work)) {
            run.invalidate("DB 배정 Agent 변경 · 계획 재생성 필요"); work.failed(run.getSummary()); return new Outcome(null,false,run.getSummary());
        }
        state(run.getCandidateId().equals(response.path("candidateId").asText()),"복구 인스턴스 불일치");
        if(action.equals("restore")) { run.replaying(); return next(work,"replay"); }
        if(action.equals("replay")) { run.verifying(); return next(work,"verify"); }
        state(action.equals("verify"),"복구 Task 유형 불일치");
        var checks=json.convertValue(response.path("checks"),new TypeReference<List<RecoveryRun.Check>>(){});
        if(run.getStatus().equals("APPROVING")) run.finishApproval(response.path("candidateId").asText(),response.path("fingerprint").asText(),checks);
        else run.complete(response.path("candidateId").asText(),response.path("fingerprint").asText(),checks);
        work.completed(resultJson);
        return new Outcome(null,List.of("PASSED","APPROVED").contains(run.getStatus()),run.getSummary());
    }
    private boolean bindingMatches(RecoveryWork work) {
        try {
            var current=request(work.getDatabaseId(),work.getAction());
            var saved=read(work.getRequestJson());
            return Objects.equals(databases.findById(work.getDatabaseId()).orElseThrow().getAssignedAgentId(),work.getAgentId())
                    && current.path("databaseName").equals(saved.path("databaseName"))
                    && current.path("schema").equals(saved.path("schema"))
                    && backups.rulesMatch(work.getDatabaseId(),saved.path("backup").path("rules"))
                    && current.path("host").equals(saved.path("host")) && current.path("port").equals(saved.path("port"));
        } catch(IllegalStateException | IllegalArgumentException e) { return false; }
    }
    private Outcome next(RecoveryWork work,String action) {
        var req=(ObjectNode)read(work.getRequestJson());req.put("action",action);
        return new Outcome(new Command(work.getAgentId(),action,req.toString()),true,"");
    }
    private JsonNode read(String value) {
        try { return json.readTree(value); } catch(Exception e) { throw new IllegalStateException("복구 작업 JSON 오류",e); }
    }
}
