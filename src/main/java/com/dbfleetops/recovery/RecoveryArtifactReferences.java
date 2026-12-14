package com.dbfleetops.recovery;
import com.dbfleetops.backup.application.BackupArtifactService;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.*;
import static org.springframework.util.Assert.state;

/** 참조 해제는 파일·복구본·작업 이력을 삭제하지 않는다. */
@Service @Transactional
public class RecoveryArtifactReferences {
 private final EntityManager em;private final BackupArtifactService artifacts;private final ObjectMapper json;
 public RecoveryArtifactReferences(EntityManager em,BackupArtifactService artifacts,ObjectMapper json){this.em=em;this.artifacts=artifacts;this.json=json;}
 private void requireStopped(Long job) {
  if(job==null)return;
  for(var task:em.createQuery("select t from OperationTask t where t.operationJobId=:job",OperationTask.class).setParameter("job",job).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList()) {
   state(!List.of(OperationTaskStatus.QUEUED,OperationTaskStatus.RUNNING,OperationTaskStatus.RECONCILING).contains(task.getStatus()),"진행 또는 종료 불명 Task가 있습니다.");
   var reservation=em.find(OperationReservation.class,"task-"+task.getId());
   state(reservation==null||reservation.isRetained(),"실행 종료를 확인하지 못한 예약이 있습니다.");
  }
 }
 private void release(String input,String owner,String field) {
  try {var backup=json.readTree(input).path(field);if(backup.path("artifactId").asLong()>0)artifacts.release(backup.path("artifactId").asLong(),owner);}
  catch(java.io.IOException e){throw new IllegalStateException("복구 참조 형식 오류",e);}
 }
 public RecoveryRun releaseRun(Long db,Long id) {
  var run=em.find(RecoveryRun.class,id,LockModeType.PESSIMISTIC_WRITE);
  if(run==null||!run.getDatabaseId().equals(db))throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  state(!run.running(),"진행 중 복구의 참조는 해제할 수 없습니다.");
  for(var work:em.createQuery("select w from RecoveryWork w where w.runId=:id",RecoveryWork.class).setParameter("id",id).getResultList())requireStopped(work.getJobId());
  run.releaseArtifacts();release(run.getPlanJson(),"run-"+id,"backupSource");return run;
 }
 public void releasePreparation(Long db,Long id) {
  var work=em.find(RecoveryWork.class,id,LockModeType.PESSIMISTIC_WRITE);
  if(work==null||!work.getDatabaseId().equals(db)||work.getRunId()!=null)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  state(!"PENDING".equals(work.getStatus()),"준비 실행 중에는 참조를 해제할 수 없습니다.");requireStopped(work.getJobId());
  release(work.getRequestJson(),"preparation-"+id,"backup");work.failed("백업 참조 해제 · 새 계획 필요");
 }
}
