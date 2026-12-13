package com.dbfleetops.operation.task.domain;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import static org.assertj.core.api.Assertions.*;
class TaskCancellationTest {
    @Test void cancellationDoesNotClaimExecutionStopped() {
        var now=LocalDateTime.now();
        var task=OperationTask.create(1L,OperationTaskType.MYSQL_LOGICAL_BACKUP,"{}");
        task.acquire(now,now.plusMinutes(1));
        task.requestCancellation(now);
        assertThat(task.getStatus()).isEqualTo(OperationTaskStatus.RUNNING);
        assertThat(task.isCancellationRequested()).isTrue();
        assertThatThrownBy(()->task.renewLease(1,now.plusSeconds(1),now.plusMinutes(2)))
                .isInstanceOf(TaskExecutionConflictException.class);
    }
}
