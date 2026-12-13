package com.dbfleetops.operation.job.application.service;

import com.dbfleetops.operation.job.application.provided.JobOperations;
import com.dbfleetops.operation.shared.application.required.AuditWriter;
import com.dbfleetops.operation.job.application.required.ConfigurationChange;
import com.dbfleetops.operation.shared.application.required.DatabaseExecutionTarget;
import com.dbfleetops.operation.shared.application.required.DatabaseReader;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.job.dto.ConfigurationApplyParameterRequest;
import com.dbfleetops.operation.job.dto.CreateBackupJobRequest;
import com.dbfleetops.operation.job.dto.CreateConfigurationApplyJobRequest;
import com.dbfleetops.operation.job.dto.CreateConfigurationCheckJobRequest;
import com.dbfleetops.operation.job.dto.OperationJobResponse;
import com.dbfleetops.operation.job.dto.BackupBinlogPosition;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskStatus;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.dbfleetops.operation.job.domain.JobType.BACKUP;
import static com.dbfleetops.operation.job.domain.JobType.CONFIGURATION_APPLY;
import static com.dbfleetops.operation.job.domain.JobType.CONFIGURATION_CHECK;
import static org.springframework.util.Assert.hasText;
import static org.springframework.util.Assert.noNullElements;
import static org.springframework.util.Assert.notEmpty;
import static org.springframework.util.Assert.notNull;
import static org.springframework.util.Assert.state;

@Service
public class JobService implements JobOperations {

    private final DatabaseReader databases;
    private final JobStore jobs;
    private final AuditWriter audit;
    private final ConfigurationChange configurationChanges;
    private final JobPayloadFactory payloads;
    private final ConfigurationCommandFactory configurationCommands;
    private final Clock clock;
    private final TaskStore tasks;
    private final ObjectMapper objectMapper;

    public JobService(DatabaseReader databases, JobStore jobs, AuditWriter audit,
            ConfigurationChange configurationChanges, JobPayloadFactory payloads,
            ConfigurationCommandFactory configurationCommands, Clock clock,
            TaskStore tasks, ObjectMapper objectMapper) {
        this.databases = databases;
        this.jobs = jobs;
        this.audit = audit;
        this.configurationChanges = configurationChanges;
        this.payloads = payloads;
        this.configurationCommands = configurationCommands;
        this.clock = clock;
        this.tasks = tasks;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public OperationJobResponse createBackupJob(Long databaseId, String duplicateKey,
            CreateBackupJobRequest request) {
        validateBackupRequest(request);

        DatabaseExecutionTarget database = requireActiveDatabase(databaseId);

        return submitBackup(database.id(), duplicateKey, request);
    }

    @Override
    @Transactional
    public OperationJobResponse createConfigurationCheckJob(Long databaseId, String duplicateKey,
            CreateConfigurationCheckJobRequest request) {
        validateCheckRequest(request);

        DatabaseExecutionTarget database = requireActiveDatabase(databaseId);

        return submitConfigurationCheck(database.id(), duplicateKey, request);
    }

    @Override
    @Transactional
    public OperationJobResponse createConfigurationApplyJob(Long databaseId, String duplicateKey,
            CreateConfigurationApplyJobRequest request) {
        validateApplyRequest(request);

        DatabaseExecutionTarget database = requireActiveDatabase(databaseId);

        return submitConfigurationApply(database.id(), duplicateKey, request);
    }

    @Override
    @Transactional(readOnly = true)
    public OperationJobResponse getJob(Long jobId) {
        notNull(jobId, "Job ID는 필수입니다.");

        OperationJob job = jobs.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Job을 찾을 수 없습니다. jobId=" + jobId));

        return OperationJobResponse.from(job);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BackupBinlogPosition> getBackupBinlogPosition(Long jobId) {
        if (getJob(jobId).jobType() != BACKUP) {
            return Optional.empty();
        }
        return tasks.findByJob(jobId).stream()
                .filter(task -> task.getTaskType() == OperationTaskType.MYSQL_LOGICAL_BACKUP
                        && task.getStatus() == OperationTaskStatus.SUCCEEDED)
                .map(OperationTask::getResultPayloadJson)
                .filter(result -> result != null && !result.isBlank())
                .findFirst()
                .flatMap(this::readBinlogPosition);
    }

    private Optional<BackupBinlogPosition> readBinlogPosition(String taskResult) {
        try {
            var position = objectMapper.readTree(taskResult).path("binlogPosition");
            var file = position.path("file");
            var offset = position.path("position");
            if (!file.isTextual() || file.textValue().isBlank() || !offset.isIntegralNumber()
                    || !offset.canConvertToLong() || offset.longValue() < 4
                    || offset.longValue() > 9_007_199_254_740_991L) {
                return Optional.empty();
            }
            return Optional.of(new BackupBinlogPosition(file.textValue(), offset.longValue()));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("백업 Task 결과를 읽을 수 없습니다.", exception);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<OperationJobResponse> getJobs() {
        return jobs.findLatest().stream()
                .map(OperationJobResponse::from)
                .toList();
    }

    private OperationJobResponse submitBackup(Long databaseId, String duplicateKey,
            CreateBackupJobRequest request) {
        Optional<OperationJob> existingJob = findDuplicateJob(databaseId, BACKUP, duplicateKey);

        if (existingJob.isPresent()) {
            validateDuplicateContent(existingJob.get(), payloads.backup(request));
            return OperationJobResponse.from(existingJob.get());
        }

        return saveBackup(databaseId, duplicateKey, request);
    }

    private OperationJobResponse submitConfigurationCheck(Long databaseId, String duplicateKey,
            CreateConfigurationCheckJobRequest request) {
        Optional<OperationJob> existingJob = findDuplicateJob(
                databaseId, CONFIGURATION_CHECK, duplicateKey);

        if (existingJob.isPresent()) {
            validateDuplicateContent(existingJob.get(), payloads.configurationCheck(request));
            return OperationJobResponse.from(existingJob.get());
        }

        return saveConfigurationCheck(databaseId, duplicateKey, request);
    }

    private OperationJobResponse submitConfigurationApply(Long databaseId, String duplicateKey,
            CreateConfigurationApplyJobRequest request) {
        Optional<OperationJob> existingJob = findDuplicateJob(
                databaseId, CONFIGURATION_APPLY, duplicateKey);

        if (existingJob.isPresent()) {
            validateDuplicateContent(existingJob.get(), payloads.configurationApply(request));
            return OperationJobResponse.from(existingJob.get());
        }

        configurationChanges.validate(configurationCommands.change(databaseId, request));

        return saveConfigurationApply(databaseId, duplicateKey, request);
    }

    private void validateDuplicateContent(OperationJob job, String payload) {
        if (!java.util.Objects.equals(job.getRequestPayload(), payload)) {
            throw new IllegalArgumentException("같은 요청 ID를 다른 내용으로 재사용할 수 없습니다.");
        }
    }

    private Optional<OperationJob> findDuplicateJob(Long databaseId, JobType jobType,
            String duplicateKey) {
        if (!org.springframework.util.StringUtils.hasText(duplicateKey)) {
            return Optional.empty();
        }

        return jobs.findDuplicate(databaseId, jobType, duplicateKey);
    }

    private DatabaseExecutionTarget requireActiveDatabase(Long databaseId) {
        notNull(databaseId, "관리 DB ID는 필수입니다.");

        databases.lockDatabase(databaseId);
        DatabaseExecutionTarget database = databases.findDatabase(databaseId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "관리 DB를 찾을 수 없습니다. databaseId=" + databaseId));

        state(database.active(), "비활성 관리 DB에는 Job을 생성할 수 없습니다.");

        return database;
    }

    private OperationJobResponse saveBackup(Long databaseId, String duplicateKey,
            CreateBackupJobRequest request) {
        OperationJob job = OperationJob.create(
                BACKUP,
                databaseId,
                request.requestedBy(),
                duplicateKey,
                payloads.backup(request),
                now());

        String message = "Backup job created. databaseId=" + databaseId;

        return saveCreatedJob(job, request.requestedBy(), message);
    }

    private OperationJobResponse saveConfigurationCheck(Long databaseId, String duplicateKey,
            CreateConfigurationCheckJobRequest request) {
        OperationJob job = OperationJob.create(
                CONFIGURATION_CHECK,
                databaseId,
                request.requestedBy(),
                duplicateKey,
                payloads.configurationCheck(request),
                now());

        String message = "Configuration check job created. databaseId=" + databaseId
                + ", profileId=" + request.profileId();

        return saveCreatedJob(job, request.requestedBy(), message);
    }

    private OperationJobResponse saveConfigurationApply(Long databaseId, String duplicateKey,
            CreateConfigurationApplyJobRequest request) {
        OperationJob job = OperationJob.create(
                CONFIGURATION_APPLY,
                databaseId,
                request.requestedBy(),
                duplicateKey,
                payloads.configurationApply(request),
                now());

        var target=databases.findDatabase(databaseId).orElseThrow();
        job.captureTarget(target.topologyVersion(),target.instanceId());

        String message = "Configuration apply job created. databaseId=" + databaseId
                + ", profileId=" + request.profileId()
                + ", parameterCount=" + request.parameters().size();

        return saveCreatedJob(job, request.requestedBy(), message);
    }

    private OperationJobResponse saveCreatedJob(OperationJob job, String requestedBy,
            String auditMessage) {
        OperationJob savedJob = jobs.save(job);

        audit.record(
                requestedBy,
                "JOB_CREATED",
                "OPERATION_JOB",
                String.valueOf(savedJob.getId()),
                "SUCCESS",
                auditMessage);

        return OperationJobResponse.from(savedJob);
    }

    private void validateBackupRequest(CreateBackupJobRequest request) {
        notNull(request, "백업 요청은 필수입니다.");
        hasText(request.requestedBy(), "요청자는 필수입니다.");
    }

    private void validateCheckRequest(CreateConfigurationCheckJobRequest request) {
        notNull(request, "설정 점검 요청은 필수입니다.");
        notNull(request.profileId(), "설정 기준 ID는 필수입니다.");
        hasText(request.requestedBy(), "요청자는 필수입니다.");
    }

    private void validateApplyRequest(CreateConfigurationApplyJobRequest request) {
        notNull(request, "설정 적용 요청은 필수입니다.");
        notNull(request.profileId(), "설정 기준 ID는 필수입니다.");
        hasText(request.requestedBy(), "요청자는 필수입니다.");
        notEmpty(request.parameters(), "적용할 설정 항목은 필수입니다.");
        noNullElements(request.parameters(), "설정 항목은 null일 수 없습니다.");

        request.parameters().forEach(this::validateParameter);
    }

    private void validateParameter(ConfigurationApplyParameterRequest parameter) {
        hasText(parameter.parameterName(), "설정 항목 이름은 필수입니다.");
        hasText(parameter.targetValue(), "적용할 설정값은 필수입니다.");
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }
}
