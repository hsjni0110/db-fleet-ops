package com.dbfleetops.operation.workflow.application.required;

public interface RecoveryCommands {
    record Command(Long agentId, String action, String parametersJson) {}
    record Outcome(Command next, boolean passed, String summary) {}
    Command start(Long jobId);
    Outcome complete(Long jobId, String action, String resultJson);
}
