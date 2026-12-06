package com.dbfleetops.operation.task.application.service;
import com.dbfleetops.operation.task.application.required.*;
import com.dbfleetops.operation.shared.application.required.AuditWriter;
import com.dbfleetops.operation.task.domain.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class RecoveryLeaseExpiryTest {
 @Test void expiredMutatingTaskTimesOutImmediatelyWhileVerificationCanRetry() {
  var clock=Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"),ZoneOffset.UTC);var now=LocalDateTime.now(clock);
  var restore=OperationTask.createForJob(1L,2L,OperationTaskType.MYSQL_RECOVERY_RESTORE,"{}");
  var replay=OperationTask.createForJob(1L,3L,OperationTaskType.MYSQL_RECOVERY_REPLAY,"{}");
  var verifyTask=OperationTask.createForJob(1L,4L,OperationTaskType.MYSQL_RECOVERY_VERIFY,"{}");
  for(var task:List.of(restore,replay,verifyTask)) task.acquire(now.minusMinutes(2),now.minusMinutes(1));
  var tasks=mock(TaskStore.class);var jobs=mock(LinkedJobFailure.class);
  when(tasks.findExpiredForUpdate(OperationTaskStatus.RUNNING,now,100)).thenReturn(List.of(restore,replay,verifyTask));
  var policy=new OperationTaskLeaseProperties(Duration.ofSeconds(60),Duration.ofSeconds(20),Duration.ofSeconds(5),3,100);
  new ExpiredTaskService(tasks,policy,mock(AuditWriter.class),clock,jobs).recoverExpiredTasks();
  assertThat(restore.getStatus()).isEqualTo(OperationTaskStatus.TIMED_OUT);
  assertThat(replay.getStatus()).isEqualTo(OperationTaskStatus.TIMED_OUT);
  assertThat(verifyTask.getStatus()).isEqualTo(OperationTaskStatus.QUEUED);
  verify(jobs).timeout(eq(2L),eq("TASK_LEASE_EXPIRED"),anyString());
  verify(jobs).timeout(eq(3L),eq("TASK_LEASE_EXPIRED"),anyString());
  assertThatThrownBy(()->restore.acceptSuccessReport(1,"late","hash","{}",now)).isInstanceOf(TaskExecutionConflictException.class);
 }
}
