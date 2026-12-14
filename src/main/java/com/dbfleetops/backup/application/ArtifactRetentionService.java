package com.dbfleetops.backup.application;

import com.dbfleetops.backup.domain.*;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.*;
import java.util.*;

/** 삭제 결정과 복구 참조는 같은 산출물 행 잠금으로 직렬화한다. */
@Service @Transactional
public class ArtifactRetentionService {
 private final EntityManager em;
 private final BackupArtifactService artifacts;
 private final ObjectMapper json;
 public ArtifactRetentionService(EntityManager em,BackupArtifactService artifacts,ObjectMapper json) {this.em=em;this.artifacts=artifacts;this.json=json;}
 private ResponseStatusException blocked(String message) {return new ResponseStatusException(HttpStatus.CONFLICT,message);}
 private BackupArtifact lock(Long id) {var a=em.find(BackupArtifact.class,id,LockModeType.PESSIMISTIC_WRITE);if(a==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);return a;}
 public Map<String,Object> retire(Long databaseId,Long id,String requestId) {
  try {UUID.fromString(requestId);}catch(Exception e){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"정리 요청 UUID가 필요합니다.");}
  var a=lock(id);if(!Objects.equals(a.getDatabaseId(),databaseId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  if(requestId.equals(a.getRetireRequestId())) return Map.of("jobId",a.getRetireJobId(),"state",a.getState());
  var policy=em.find(BackupPolicy.class,databaseId);
  if(artifacts.hasReferences(id)) throw blocked("복구가 참조 중인 백업·로그는 삭제할 수 없습니다.");
  if(policy==null||!a.getCreatedAt().plusSeconds(policy.getRetentionDays()*86400L).isBefore(Instant.now())) throw blocked("보존 기간이 지나지 않았습니다.");
  if(!Set.of("AVAILABLE","VALIDATED","INVALID").contains(a.getState())||a.getHostId()==null) throw blocked("출처와 정리 상태 확인이 필요합니다.");
  var job=OperationJob.create(JobType.ARTIFACT_RETIRE,databaseId,"operator",requestId,id.toString(),LocalDateTime.now());em.persist(job);em.flush();
  a.deleting(job.getId(),requestId);return Map.of("jobId",job.getId(),"state",a.getState());
 }
 public void cancelBeforeExecution(OperationJob job,List<OperationTask> tasks) {
  if(job.getJobType()!=JobType.ARTIFACT_RETIRE||tasks.stream().anyMatch(t->t.getExecutionAttempt()!=0))return;
  var a=lock(Long.valueOf(job.getRequestPayload()));
  if(!"DELETING".equals(a.getState())||!Objects.equals(a.getRetireJobId(),job.getId()))return;
  for(var task:tasks)if(em.find(OperationReservation.class,"task-"+task.getId())!=null)return;
  a.cancelUnstartedRetirement();
 }
 public void start(OperationJob job) {
  var a=lock(Long.valueOf(job.getRequestPayload()));
  if(!Objects.equals(a.getRetireJobId(),job.getId())||!"DELETING".equals(a.getState())||artifacts.hasReferences(a.getId())) throw blocked("정리 대상 변경");
  if(!em.createQuery("select t from OperationTask t where t.operationJobId=:job",OperationTask.class).setParameter("job",job.getId()).getResultList().isEmpty()) return;
  var payload=json.createObjectNode().put("artifactId",a.getId()).put("hostId",a.getHostId()).put("file",a.getFilePath()).put("checksum",a.getChecksum());
  em.persist(OperationTask.createForJob(a.getAgentId(),job.getId(),OperationTaskType.MYSQL_ARTIFACT_DELETE,payload.toString()));
 }
 public String admit(OperationTask task,OperationJob job) {
  if(job.getJobType()!=JobType.ARTIFACT_RETIRE) return "정리 Job 종류 불일치";
  var a=lock(Long.valueOf(job.getRequestPayload()));
  var host=em.find(ManagedHost.class,a.getHostId(),LockModeType.PESSIMISTIC_WRITE);
  if(host==null||!Objects.equals(host.getAgentId(),task.getAgentId())||!Objects.equals(a.getAgentId(),task.getAgentId())||!Objects.equals(a.getRetireJobId(),job.getId())||!"DELETING".equals(a.getState())||artifacts.hasReferences(a.getId())) return "정리 소유권·참조 상태 변경";
  try {
   var p=json.readTree(task.getParametersJson());
   if(p.path("artifactId").asLong()!=a.getId()||!a.getHostId().equals(p.path("hostId").asText())||!a.getFilePath().equals(p.path("file").asText())||!a.getChecksum().equals(p.path("checksum").asText())) return "정리 명령 내용 변경";
  }catch(Exception e){return "정리 명령 형식 오류";}
  var key="task-"+task.getId();if(em.find(OperationReservation.class,key)!=null) return "이전 정리 실행 확인 필요";
  em.persist(new OperationReservation(key,a.getHostId(),"artifact-"+a.getId(),OperationGuard.Kind.RETIRE,OperationGuard.Resources.NONE));return null;
 }
 public void result(OperationTask task,String result) {
  var job=em.find(OperationJob.class,task.getOperationJobId(),LockModeType.PESSIMISTIC_WRITE);var a=lock(Long.valueOf(job.getRequestPayload()));
  try {
   var p=json.readTree(result);
   if(!"DELETED".equals(p.path("state").asText())||p.path("artifactId").asLong()!=a.getId()||!a.getHostId().equals(p.path("hostId").asText())) throw new IllegalArgumentException();
   a.deleted();em.createQuery("update BinlogSegment s set s.state='DELETED' where s.artifactId=:id").setParameter("id",a.getId()).executeUpdate();if(job.getStatus()==JobStatus.RUNNING) job.succeed(LocalDateTime.now(),"백업·로그 정리 완료 · 작업 이력 보존");
  }catch(Exception e){a.warning("파일 정리 미확인 · 실행 기록과 파일 확인 필요");if(job.getStatus()==JobStatus.RUNNING) job.fail(LocalDateTime.now(),"ARTIFACT_RETIRE_UNKNOWN",a.getReason());}
 }
}
