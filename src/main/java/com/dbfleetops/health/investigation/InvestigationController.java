package com.dbfleetops.health.investigation;

import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/investigations")
public class InvestigationController {
    private final InvestigationService service;

    public InvestigationController(InvestigationService service) {
        this.service = service;
    }

    /** 현재 MySQL 진단 자료를 수집해 관측으로 저장합니다. 수집 실패 항목은 evidence의 상태로 구분합니다. */
    @PostMapping
    public InvestigationService.Observation capture(@PathVariable Long databaseId) {
        return service.capture(databaseId);
    }

    /** 최대 7일 구간의 관측을 최신순으로 최대 200개 반환합니다. */
    @GetMapping
    public List<InvestigationService.Observation> history(
            @PathVariable Long databaseId, @RequestParam Instant from, @RequestParam Instant to) {
        return service.history(databaseId, from, to);
    }

    /** 해당 DB에 속한 저장 관측을 조회합니다. 다른 DB의 관측 ID는 거부합니다. */
    @GetMapping("/{id}")
    public InvestigationService.Observation get(
            @PathVariable Long databaseId, @PathVariable("id") Long observationId) {
        return service.get(databaseId, observationId);
    }

    /** 선택한 실행에 저장된 실행계획 근거를 수집 순서로 조회합니다. */
    @GetMapping("/{id}/plans")
    public List<DiagnosticEvidence> plans(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam String execution) {
        return service.plans(databaseId, observationId, execution);
    }

    /** 현재 실행계획 또는 estimate=true인 경우 현재 조건의 예상 계획을 조회합니다. 조회 불가 사유는 근거 상태로 반환합니다. */
    @PostMapping("/{id}/plans")
    public DiagnosticEvidence plan(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam String execution,
            @RequestParam(defaultValue = "false") boolean estimate) {
        return service.plan(databaseId, observationId, execution, estimate);
    }

    /** 선택한 실행에 저장된 인덱스 조회 결과를 수집 순서로 반환합니다. */
    @GetMapping("/{id}/indexes")
    public List<DiagnosticEvidence> savedIndexes(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam String execution) {
        return service.savedIndexes(databaseId, observationId, execution);
    }

    /** 관측이나 계획에서 확인된 테이블의 현재 인덱스를 조회해 저장합니다. 과거 인덱스 구성을 복원하지 않습니다. */
    @PostMapping("/{id}/indexes")
    public DiagnosticEvidence indexes(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam String execution,
            @RequestParam String schema,
            @RequestParam String table) {
        return service.indexes(databaseId, observationId, execution, schema, table);
    }

    /** 요청 ID 또는 Trace ID의 부분 문자열과 연관된 관측 내 실행 키를 반환합니다. */
    @GetMapping("/{id}/request-matches")
    public List<String> matches(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam String request) {
        return service.requestMatches(databaseId, observationId, request);
    }

    /** 애플리케이션이 보고한 DB 연결 사용 구간과 Trace를 검증해 저장합니다. Trace를 자동 수집하지 않습니다. */
    @PostMapping("/request-traces")
    public InvestigationService.RequestTrace trace(
            @PathVariable Long databaseId, @RequestBody InvestigationService.RequestTrace trace) {
        return service.addTrace(databaseId, trace);
    }

    /** 서버·스레드·세션이 일치하고 선택 실행 또는 차단 트랜잭션과 연결 사용 구간이 겹치는 Trace를 반환합니다. */
    @GetMapping("/{id}/request-traces")
    public List<InvestigationService.RequestTrace> traces(
            @PathVariable Long databaseId,
            @PathVariable("id") Long observationId,
            @RequestParam long thread,
            @RequestParam long session,
            @RequestParam(required = false) String execution,
            @RequestParam(required = false) String transaction) {
        return service.traces(databaseId, observationId, thread, session, execution, transaction);
    }
}
