package com.dbfleetops.operation.task.domain;

import lombok.Getter;

import jakarta.persistence.*;

import java.time.LocalDateTime;

import static org.springframework.util.Assert.hasText;
import static org.springframework.util.Assert.notNull;

@Getter
@Entity
@Table(name = "operation_task", indexes = @Index(
        name = "idx_operation_task_status_lease_expires_at",
        columnList = "status, leaseExpiresAt"))
public class OperationTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long agentId;

    private Long operationJobId;

    private Long credentialId;
    private String expectedTopologyVersion;
    private String expectedInstanceId;
    public void captureTarget(String topologyVersion, String instanceId) {
        requireExecution(status==OperationTaskStatus.QUEUED && executionAttempt==0,"새 명령만 대상을 고정할 수 있습니다.");
        if(expectedTopologyVersion!=null) return;
        expectedTopologyVersion=topologyVersion; expectedInstanceId=instanceId;
    }


    @Enumerated(EnumType.STRING)
    private OperationTaskType taskType;

    @Enumerated(EnumType.STRING)
    private OperationTaskStatus status;

    @Lob @Column(columnDefinition = "LONGTEXT")
    private String parametersJson;

    @Lob @Column(columnDefinition = "LONGTEXT")
    private String resultPayloadJson;

    private String errorCode;

    @Column(length = 2000)
    private String errorMessage;

    private LocalDateTime startedAt;

    private LocalDateTime completedAt;

    private int executionAttempt;
    private boolean cancellationRequested;

    private LocalDateTime leaseExpiresAt;

    private LocalDateTime lastProgressAt;

    @Column(length = 36)
    private String resultReportId;

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private ResultReportType resultReportType;

    @Column(length = 64)
    private String resultReportFingerprint;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    protected OperationTask() {}

    private OperationTask(Long agentId, Long operationJobId, Long credentialId,
            OperationTaskType taskType, String parametersJson) {
        notNull(agentId, "Agent 식별자는 필수입니다.");
        notNull(taskType, "작업 유형은 필수입니다.");

        this.agentId = agentId;
        this.operationJobId = operationJobId;
        this.credentialId = credentialId;
        this.taskType = taskType;
        this.parametersJson = parametersJson;
        this.status = OperationTaskStatus.QUEUED;
        this.executionAttempt = 0;
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
    }

    public static OperationTask create(Long agentId, OperationTaskType taskType,
            String parametersJson) {
        return new OperationTask(agentId, null, null, taskType, parametersJson);
    }

    public static OperationTask createForJob(Long agentId, Long operationJobId,
            OperationTaskType taskType, String parametersJson) {
        notNull(operationJobId, "Operation Job 식별자는 필수입니다.");

        return new OperationTask(agentId, operationJobId, null, taskType, parametersJson);
    }

    public static OperationTask createForJob(Long agentId, Long operationJobId, Long credentialId,
            OperationTaskType taskType, String parametersJson) {
        notNull(operationJobId, "Operation Job 식별자는 필수입니다.");
        notNull(credentialId, "Credential 식별자는 필수입니다.");
        return new OperationTask(agentId, operationJobId, credentialId, taskType, parametersJson);
    }

    public void requestCancellation(LocalDateTime now) {
        requireExecution(status == OperationTaskStatus.RUNNING || status == OperationTaskStatus.QUEUED,
                "실행 중이거나 대기 중인 Task만 취소 요청할 수 있습니다.");
        cancellationRequested=true;
        errorCode="CANCELLATION_REQUESTED";
        errorMessage="취소 요청됨 · 실제 실행 종료 확인 전까지 예약 유지";
        if(status==OperationTaskStatus.QUEUED) { status=OperationTaskStatus.CANCELLED; completedAt=now; }
        updatedAt=now;
    }

    public void bindParameters(String parameters) {
        requireExecution(status == OperationTaskStatus.QUEUED,"대기 중인 명령만 대상 정보를 고정할 수 있습니다.");
        this.parametersJson=parameters;
    }

    public void block(String reason, LocalDateTime now) {
        requireExecution(status == OperationTaskStatus.QUEUED, "대기 중인 Task만 차단할 수 있습니다.");
        status=OperationTaskStatus.BLOCKED;
        errorCode="OPERATION_BLOCKED";
        errorMessage=reason;
        updatedAt=now;
    }

    public void acquire(LocalDateTime now, LocalDateTime leaseExpiresAt) {
        requireExecution(status == OperationTaskStatus.QUEUED,
                "대기 중인 Task만 시작할 수 있습니다. 현재 상태=" + status);
        notNull(now, "선점 시각은 필수입니다.");
        notNull(leaseExpiresAt, "Lease 만료 시각은 필수입니다.");
        requireExecution(leaseExpiresAt.isAfter(now), "Lease 만료 시각은 선점 시각보다 뒤여야 합니다.");

        this.status = OperationTaskStatus.RUNNING;
        this.executionAttempt++;
        this.startedAt = now;
        this.leaseExpiresAt = leaseExpiresAt;
        this.lastProgressAt = now;
        this.updatedAt = now;
    }

    public void renewLease(int attempt, LocalDateTime now, LocalDateTime newLeaseExpiresAt) {
        validateActiveExecution(attempt, now);
        requireExecution(!cancellationRequested,"취소 요청된 작업입니다.");
        notNull(newLeaseExpiresAt, "새 Lease 만료 시각은 필수입니다.");
        requireExecution(newLeaseExpiresAt.isAfter(now), "새 Lease 만료 시각은 현재 시각보다 뒤여야 합니다.");

        this.leaseExpiresAt = newLeaseExpiresAt;
        this.lastProgressAt = now;
        this.updatedAt = now;
    }

    public void validateCredentialAccess(int attempt, LocalDateTime now) {
        validateActiveExecution(attempt, now);
        requireExecution(credentialId != null, "Credential이 없는 Task입니다.");
    }

    public ResultReportAcceptance acceptSuccessReport(int attempt, String reportId,
            String fingerprint, String resultPayloadJson, LocalDateTime now) {
        if (status != OperationTaskStatus.RUNNING && status != OperationTaskStatus.RECONCILING) {
            validateDuplicateReport(attempt, reportId, ResultReportType.SUCCESS, fingerprint);
            return ResultReportAcceptance.DUPLICATE;
        }
        validateResultExecution(attempt,now);

        this.status = OperationTaskStatus.SUCCEEDED;
        this.resultReportId = reportId;
        this.resultReportType = ResultReportType.SUCCESS;
        this.resultReportFingerprint = fingerprint;
        this.resultPayloadJson = resultPayloadJson;
        this.completedAt = now;
        this.lastProgressAt = now;
        this.updatedAt = now;
        return ResultReportAcceptance.ACCEPTED;
    }

    public ResultReportAcceptance acceptFailureReport(int attempt, String reportId,
            String fingerprint, String errorCode, String errorMessage, LocalDateTime now) {
        if (status != OperationTaskStatus.RUNNING && status != OperationTaskStatus.RECONCILING) {
            validateDuplicateReport(attempt, reportId, ResultReportType.FAILURE, fingerprint);
            return ResultReportAcceptance.DUPLICATE;
        }
        validateResultExecution(attempt,now);
        hasText(errorCode, "오류 코드는 필수입니다.");

        this.status = OperationTaskStatus.FAILED;
        this.resultReportId = reportId;
        this.resultReportType = ResultReportType.FAILURE;
        this.resultReportFingerprint = fingerprint;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.completedAt = now;
        this.lastProgressAt = now;
        this.updatedAt = now;
        return ResultReportAcceptance.ACCEPTED;
    }

    public void requeueExpiredLease(LocalDateTime now, int maximumAttempts) {
        validateExpiredLease(now);
        requireExecution(executionAttempt < maximumAttempts,
                "최대 실행 횟수에 도달한 Task는 재대기할 수 없습니다.");

        this.status = OperationTaskStatus.QUEUED;
        this.leaseExpiresAt = null;
        this.lastProgressAt = null;
        this.updatedAt = now;
    }

    public void reconcileExpiredLease(LocalDateTime now) {
        validateExpiredLease(now);
        status=OperationTaskStatus.RECONCILING;
        errorCode="EXECUTION_RECONCILING";
        errorMessage="외부 실행 종료 미확인 · 동일 실행 번호의 결과만 수락";
        updatedAt=now;
    }
    private void validateResultExecution(int attempt, LocalDateTime now) {
        if(status==OperationTaskStatus.RECONCILING) {
            requireExecution(executionAttempt==attempt,"재조정 실행 번호 불일치");
        } else validateActiveExecution(attempt,now);
    }

    public void timeoutExpiredLease(LocalDateTime now, int maximumAttempts) {
        validateExpiredLease(now);
        requireExecution(executionAttempt >= maximumAttempts,
                "실행 횟수가 남은 Task는 최종 시간 초과 처리할 수 없습니다.");

        this.status = OperationTaskStatus.TIMED_OUT;
        this.errorCode = "TASK_LEASE_EXPIRED";
        this.errorMessage = "Task lease expired after maximum execution attempts.";
        this.completedAt = now;
        this.updatedAt = now;
    }

    private void validateActiveExecution(int attempt, LocalDateTime now) {
        requireExecution(status == OperationTaskStatus.RUNNING,
                "실행 중인 Task만 처리할 수 있습니다. 현재 상태=" + status);
        requireExecution(executionAttempt == attempt,
                "현재 실행 번호와 일치하지 않습니다. 현재=" + executionAttempt + ", 요청=" + attempt);
        notNull(now, "현재 시각은 필수입니다.");
        requireExecution(leaseExpiresAt != null && leaseExpiresAt.isAfter(now),
                "Task Lease가 만료되었습니다.");
    }

    private void validateDuplicateReport(int attempt, String reportId, ResultReportType reportType,
            String fingerprint) {
        requireExecution(status == OperationTaskStatus.SUCCEEDED || status == OperationTaskStatus.FAILED,
                "완료된 성공 또는 실패 Task만 결과를 재보고할 수 있습니다. 현재 상태=" + status);
        requireExecution(executionAttempt == attempt,
                "현재 실행 번호와 일치하지 않습니다. 현재=" + executionAttempt + ", 요청=" + attempt);
        requireExecution(java.util.Objects.equals(resultReportId, reportId),
                "기존 결과 보고 식별자와 일치하지 않습니다.");
        requireExecution(resultReportType == reportType, "기존 결과 보고 종류와 일치하지 않습니다.");
        requireExecution(java.util.Objects.equals(resultReportFingerprint, fingerprint),
                "기존 결과 보고 내용과 일치하지 않습니다.");
    }

    private void validateExpiredLease(LocalDateTime now) {
        requireExecution(status == OperationTaskStatus.RUNNING,
                "실행 중인 Task만 Lease 만료 처리할 수 있습니다. 현재 상태=" + status);
        notNull(now, "현재 시각은 필수입니다.");
        requireExecution(leaseExpiresAt != null && !leaseExpiresAt.isAfter(now),
                "Task Lease가 아직 유효합니다.");
    }

    private void requireExecution(boolean condition, String message) {
        if (!condition) {
            throw new TaskExecutionConflictException(message);
        }
    }

}
