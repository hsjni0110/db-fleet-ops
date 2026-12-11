package com.dbfleetops.operation.task.adapter.webapi;

import com.dbfleetops.operation.task.application.provided.AgentTasks;
import com.dbfleetops.operation.task.application.provided.TaskAcquisition;
import com.dbfleetops.operation.task.application.provided.TaskCredential;
import com.dbfleetops.operation.task.application.provided.TaskLease;
import com.dbfleetops.operation.task.application.provided.TaskReports;
import com.dbfleetops.operation.task.dto.CompleteOperationTaskRequest;
import com.dbfleetops.operation.task.dto.CreateOperationTaskRequest;
import com.dbfleetops.operation.task.dto.FailOperationTaskRequest;
import com.dbfleetops.operation.task.dto.NextOperationTaskResponse;
import com.dbfleetops.operation.task.dto.OperationTaskLeaseResponse;
import com.dbfleetops.operation.task.dto.OperationTaskResponse;
import com.dbfleetops.operation.task.dto.RenewOperationTaskLeaseRequest;
import com.dbfleetops.operation.task.dto.ResolveTaskCredentialRequest;
import com.dbfleetops.operation.task.dto.TaskCredentialResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/internal/v1/agents")
public class AgentOperationTaskController {

    private final AgentTasks operationTaskService;
    private final TaskReports taskReportService;
    private final TaskAcquisition operationTaskAcquisitionService;
    private final TaskLease operationTaskLeaseService;
    private final TaskCredential taskCredentialService;

    public AgentOperationTaskController(AgentTasks operationTaskService, TaskReports taskReportService,
            TaskAcquisition operationTaskAcquisitionService,
            TaskLease operationTaskLeaseService,
            TaskCredential taskCredentialService) {
        this.operationTaskService = operationTaskService;
        this.taskReportService = taskReportService;
        this.operationTaskAcquisitionService = operationTaskAcquisitionService;
        this.operationTaskLeaseService = operationTaskLeaseService;
        this.taskCredentialService = taskCredentialService;
    }

    /** Agent 인증, 실행 번호와 유효한 Lease를 확인한 뒤 해당 Task의 DB 접속 정보를 반환합니다. */
    @PostMapping("/{agentId}/tasks/{taskId}/credential")
    public ResponseEntity<com.dbfleetops.operation.task.dto.TaskCredentialResponse> credential(
            @PathVariable Long agentId, @PathVariable Long taskId,
            @Valid @RequestBody com.dbfleetops.operation.task.dto.ResolveTaskCredentialRequest request) {
        return ResponseEntity.ok(taskCredentialService.resolve(agentId, taskId, request));
    }

    /** Agent가 나중에 선점할 Task를 생성합니다. 이 요청에서 작업을 실행하지 않습니다. */
    @PostMapping("/tasks")
    public ResponseEntity<OperationTaskResponse> createTask(
            @RequestBody CreateOperationTaskRequest request) {
        return ResponseEntity.ok(operationTaskService.createTask(request));
    }

    /** Agent 토큰을 검증하고 대기 Task 하나를 선점합니다. 작업이 없으면 빈 선점 결과를 반환합니다. */
    @PostMapping("/{agentId}/tasks/next")
    public ResponseEntity<NextOperationTaskResponse> nextTask(@PathVariable Long agentId,
            @RequestParam String agentToken) {
        return ResponseEntity.ok(operationTaskAcquisitionService.acquireNext(agentId, agentToken));
    }

    /** Agent와 실행 번호를 확인하고 현재 Task의 실행권 만료 시각을 연장합니다. */
    @PostMapping("/{agentId}/tasks/{taskId}/lease")
    public ResponseEntity<OperationTaskLeaseResponse> renewLease(@PathVariable Long agentId,
            @PathVariable Long taskId, @Valid @RequestBody RenewOperationTaskLeaseRequest request) {
        return ResponseEntity.ok(operationTaskLeaseService.renew(agentId, taskId, request));
    }

    /** 현재 실행의 성공 보고를 반영하고 후속 작업을 진행합니다. 동일한 보고의 재전송은 중복 반영하지 않습니다. */
    @PostMapping("/{agentId}/tasks/{taskId}/complete")
    public ResponseEntity<OperationTaskResponse> completeTask(@PathVariable Long agentId,
            @PathVariable Long taskId, @Valid @RequestBody CompleteOperationTaskRequest request) {
        return ResponseEntity.ok(taskReportService.completeTask(agentId, taskId, request));
    }

    /** 현재 실행의 실패 보고를 반영하고 연결된 Job에 실패를 전달합니다. 동일 보고는 중복 반영하지 않습니다. */
    @PostMapping("/{agentId}/tasks/{taskId}/fail")
    public ResponseEntity<OperationTaskResponse> failTask(@PathVariable Long agentId,
            @PathVariable Long taskId, @Valid @RequestBody FailOperationTaskRequest request) {
        return ResponseEntity.ok(taskReportService.failTask(agentId, taskId, request));
    }
}
