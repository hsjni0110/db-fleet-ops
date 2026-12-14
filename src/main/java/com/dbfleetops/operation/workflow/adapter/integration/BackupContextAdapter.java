package com.dbfleetops.operation.workflow.adapter.integration;

import com.dbfleetops.backup.application.BackupArtifactService;
import com.dbfleetops.backup.application.BackupRestoreVerificationResultRecorder;
import com.dbfleetops.operation.workflow.application.required.BackupVerificationWriter;
import com.dbfleetops.operation.workflow.application.required.RestoreVerificationOutcome;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class BackupContextAdapter implements BackupVerificationWriter {
    private final BackupRestoreVerificationResultRecorder recorder;
    private final BackupArtifactService artifacts;

    @Autowired
    public BackupContextAdapter(
            BackupRestoreVerificationResultRecorder recorder, BackupArtifactService artifacts) {
        this.artifacts = artifacts;
        this.recorder = recorder;
    }

    public BackupContextAdapter(BackupRestoreVerificationResultRecorder recorder) {
        this(recorder, null);
    }

    public RestoreVerificationOutcome record(Long jobId, Long taskId, String payload) {
        var result = recorder.record(jobId, taskId, payload);
        if (result.isVerified() && artifacts != null)
            artifacts.recordVerified(result.backupTaskId(), taskId, payload);
        return new RestoreVerificationOutcome(
                result.isVerified(),
                result.finalErrorCode(),
                result.errorMessage() == null ? result.message() : result.errorMessage());
    }
}
