package com.dbfleetops.operation.task.adapter.integration;
import com.dbfleetops.operation.task.application.required.TaskSuccessHandler;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.provided.RecoveryTaskResults;
import org.springframework.stereotype.Component;
@Component
public class RecoveryTaskSuccessHandler implements TaskSuccessHandler {
    private final RecoveryTaskResults results;
    public RecoveryTaskSuccessHandler(RecoveryTaskResults results) { this.results=results; }
    public boolean supports(OperationTaskType type) { return type.name().startsWith("MYSQL_RECOVERY_"); }
    public void handleSuccess(OperationTask task,String json) { results.continueAfterSuccess(task.getId(),json); }
}
