package com.dbfleetops.operation.workflow.recovery;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.required.RecoveryCommands;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class RecoveryWorkflowTest {
 @Test void queuedActionsBecomeTypedAgentTasksAndExistingTaskIsNotRecreated() {
  for(String action:List.of("catalog","plan","restore","replay","verify")) {
   var jobs=mock(JobStore.class);var tasks=mock(TaskStore.class);var commands=mock(RecoveryCommands.class);
   var job=OperationJob.create(JobType.RECOVERY,1L,"user","key",LocalDateTime.now());ReflectionTestUtils.setField(job,"id",2L);
   when(jobs.findByIdForUpdate(2L)).thenReturn(Optional.of(job));
   when(commands.start(2L)).thenReturn(new RecoveryCommands.Command(3L,action,"{}"));
   var credentials=mock(com.dbfleetops.operation.shared.application.required.CredentialReader.class);
   when(credentials.findCredentialByDatabase(1L)).thenReturn(Optional.of(new com.dbfleetops.operation.shared.application.required.CredentialReference(4L,1L)));
   var flow=new RecoveryWorkflow(jobs,tasks,commands,Clock.systemUTC(),credentials);flow.execute(job);
   var captor=org.mockito.ArgumentCaptor.forClass(OperationTask.class);verify(tasks).save(captor.capture());
   assertThat(captor.getValue().getTaskType().name()).isEqualTo("MYSQL_RECOVERY_"+action.toUpperCase());
   assertThat(captor.getValue().getAgentId()).isEqualTo(3L);
   when(tasks.findByJob(2L)).thenReturn(List.of(captor.getValue()));flow.execute(job);
   verify(tasks,times(1)).save(any());verify(commands,times(1)).start(2L);
  }
 }
}
