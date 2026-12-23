package com.dbfleetops.recovery;

import com.dbfleetops.recovery.application.required.RecoveryServiceTransitions;
import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Profile("!worker")
@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/recoveries")
public class RecoveryController {
    /** 요청한 복구 상태 전이가 현재 상태와 충돌하면 HTTP 409를 반환합니다. */
    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail conflict(IllegalStateException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
    }

    private final RecoveryService service;
    private final RecoveryArtifactReferences references;

    public RecoveryController(RecoveryService service, RecoveryArtifactReferences references) {
        this.references = references;
        this.service = service;
    }

    @PostMapping("/{id}/release-artifacts")
    public RecoveryRun release(@PathVariable Long databaseId, @PathVariable Long id) {
        return references.releaseRun(databaseId, id);
    }

    @PostMapping("/preparations/{id}/release-artifacts")
    public void releasePreparation(@PathVariable Long databaseId, @PathVariable Long id) {
        references.releasePreparation(databaseId, id);
    }

    /** 복구 가능 백업과 로그 구간 조회를 대기열에 등록하고 상태 조회용 준비 작업 ID를 반환합니다. */
    @PostMapping("/catalog")
    public JsonNode catalog(@PathVariable Long databaseId) {
        return service.catalog(databaseId);
    }

    /** 저장된 준비 상태와 결과를 조회합니다. Job 실패 상태는 별도로 동기화됩니다. */
    @GetMapping("/preparations/{id}")
    public JsonNode preparation(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.preparation(databaseId, id);
    }

    /** 복구 후보를 생성하거나 실행하지 않고 계획 분석만 대기열에 등록합니다. */
    @PostMapping("/preview")
    public JsonNode preview(
            @PathVariable Long databaseId, @RequestBody RecoveryService.PlanRequest request) {
        return service.preview(databaseId, request);
    }

    /** 성공한 계획 분석 결과와 일치하는 토큰으로 복구 계획을 저장합니다. */
    @PostMapping
    public RecoveryRun create(
            @PathVariable Long databaseId, @RequestBody RecoveryService.PlanRequest request) {
        return service.create(databaseId, request);
    }

    /** 해당 DB에 저장된 최신 복구 작업 30개를 반환합니다. */
    @GetMapping
    public List<RecoveryRun> history(@PathVariable Long databaseId) {
        return service.history(databaseId);
    }

    /** 해당 DB의 복구 작업을 조회합니다. ID가 없거나 다른 DB에 속하면 HTTP 404를 반환합니다. */
    @GetMapping("/{id}")
    public RecoveryRun get(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.get(databaseId, id);
    }

    /** 계획된 작업의 복원을 비동기로 시작합니다. 이미 실행 중이면 현재 상태를 반환합니다. */
    @PostMapping("/{id}/execute")
    public RecoveryRun execute(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.execute(databaseId, id);
    }

    /** 실행이 끝난 후보를 새 후보 ID로 다시 복구하도록 대기열에 등록합니다. */
    @PostMapping("/{id}/retry")
    public RecoveryRun retry(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.retry(databaseId, id);
    }

    /** 검증 가능한 기존 복구 후보의 검사를 대기열에 등록합니다. */
    @PostMapping("/{id}/reverify")
    public RecoveryRun reverify(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.reverify(databaseId, id);
    }

    /** 검증을 통과한 서비스 재개 후보에 대해 승인 검사를 다시 수행하도록 등록합니다. */
    @PostMapping("/{id}/approve")
    public RecoveryRun approve(@PathVariable Long databaseId, @PathVariable Long id) {
        return service.approve(databaseId, id);
    }

    /** 승인된 복구본의 서비스 전환을 비동기 작업으로 요청한다. */
    @PostMapping("/{id}/switch")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.ACCEPTED)
    public RecoveryServiceTransitions.Transition switchService(
            @PathVariable Long databaseId,
            @PathVariable Long id,
            @RequestBody RecoveryServiceTransitions.Acceptance request) {
        return service.switchService(databaseId, id, request);
    }
}
