package com.dbfleetops.workload.application;

import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.workflow.domain.*;
import com.dbfleetops.topology.domain.*;
import com.dbfleetops.workload.domain.WorkloadRun;
import com.dbfleetops.workload.domain.WorkloadRun.Kind;
import com.fasterxml.jackson.databind.*;

import jakarta.persistence.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

/** 작업 명세·자원 예약·결과 이력을 관리하며 DB 연결과 부하 생성은 Agent에 위임합니다. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class WorkloadService {
    public static final ResourceRequirements RUNNER_RESOURCES =
            new ResourceRequirements(0.5, 256L * 1024 * 1024, 64L * 1024 * 1024);
    private static final int PREPARATION_SECONDS = 45;
    private static final int JOB_REPORT_GRACE_SECONDS = 30;
    private static final int MAX_RESULT_CHARACTERS = 524288;
    private static final int MAX_REASON_CHARACTERS = 2000;
    private final EntityManager em;
    private final ObjectMapper json;

    public WorkloadService(EntityManager em, ObjectMapper json) {
        this.em = em;
        this.json = json;
    }

    public record Request(String requestId, String clusterId, JsonNode spec) {}

    public record Start(String requestId, String previewId) {}

    public record View(
            String id,
            String clusterId,
            Long jobId,
            Kind kind,
            String state,
            Instant createdAt,
            Instant updatedAt,
            Instant deadline,
            boolean stopRequested,
            boolean runtimeStopped,
            String reason,
            JsonNode spec,
            JsonNode result) {}

    public View prepare(Kind kind, Request request) {
        if (kind == Kind.RUN) throw bad("실행은 완료된 미리보기를 선택해야 합니다.");
        validateId(request.requestId());
        validateSpec(request.spec(), kind);
        var cluster = requireCluster(request.clusterId());
        var existing = em.find(WorkloadRun.class, request.requestId());
        if (existing != null)
            return duplicate(existing, cluster.getId(), kind, request.spec(), null);
        return create(cluster, request.requestId(), kind, request.spec(), null);
    }

    public View start(Start request) {
        validateId(request.requestId());
        var preview = require(request.previewId());
        var cluster = requireCluster(preview.getClusterId());
        em.refresh(preview);
        var existing = em.find(WorkloadRun.class, request.requestId());
        if (existing != null) {
            if (!Objects.equals(existing.getPreviewId(), preview.getId()))
                throw conflict("같은 요청 ID에 다른 미리보기를 사용할 수 없습니다.");
            return view(existing);
        }
        if (preview.getKind() != Kind.PREVIEW
                || !preview.isRuntimeStopped()
                || !"SUCCEEDED".equals(preview.getState())) throw conflict("완료된 미리보기가 필요합니다.");
        if (preview.getTopologyVersion() != cluster.getTopologyVersion())
            throw conflict("클러스터 구성이 변경됐습니다. 미리보기를 다시 실행하세요.");
        var result = parse(preview.getResultJson());
        if (!result.path("blockedReasons").isArray() || !result.path("blockedReasons").isEmpty())
            throw conflict("미리보기의 실행 차단 조건을 먼저 해결하세요.");
        var spec = parse(preview.getSpecJson());
        validateSpec(spec, Kind.RUN);
        if (!"SELECT".equals(spec.path("operation").asText())
                && !spec.path("fingerprint")
                        .asText()
                        .equals(result.path("schema").path("fingerprint").asText()))
            throw conflict("미리보기의 스키마 신원이 일치하지 않습니다.");
        return create(cluster, request.requestId(), Kind.RUN, spec, preview.getId());
    }

    public View get(String id) {
        return view(require(id));
    }

    public List<View> list(String clusterId) {
        var query =
                clusterId == null
                        ? em.createQuery(
                                "select w from WorkloadRun w order by w.createdAt desc",
                                WorkloadRun.class)
                        : em.createQuery(
                                        "select w from WorkloadRun w where w.clusterId=:id order by"
                                                + " w.createdAt desc",
                                        WorkloadRun.class)
                                .setParameter("id", clusterId);
        return query.setMaxResults(50).getResultList().stream().map(this::view).toList();
    }

    public View stop(String id) {
        var run = lockRun(id);
        run.requestStop(Instant.now());
        em.find(OperationJob.class, run.getJobId()).requestCancellation();
        return view(run);
    }

    WorkloadRun lockRun(String id) {
        var initial = require(id);
        em.find(OperationJob.class, initial.getJobId(), LockModeType.PESSIMISTIC_WRITE);
        requireCluster(initial.getClusterId());
        em.find(ManagedHost.class, initial.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        em.flush();
        em.refresh(initial, LockModeType.PESSIMISTIC_WRITE);
        return initial;
    }

    void applyReport(
            WorkloadRun run,
            long sequence,
            String state,
            JsonNode result,
            String reason,
            boolean stopped) {
        if (result == null
                || !result.isObject()
                || result.toString().length() > MAX_RESULT_CHARACTERS)
            throw bad("결과 객체가 없거나 너무 큽니다.");
        if (reason != null && reason.length() > MAX_REASON_CHARACTERS) throw bad("결과 메시지가 너무 깁니다.");
        if ("SUCCEEDED".equals(state)
                && run.getKind() == Kind.RUN
                && !result.path("complete").asBoolean()) throw bad("완료 근거 없는 성공 보고입니다.");
        boolean accepted;
        try {
            accepted =
                    run.report(sequence, state, result.toString(), reason, stopped, Instant.now());
        } catch (IllegalArgumentException invalid) {
            throw bad(invalid.getMessage());
        }
        if (!accepted) return;
        var reservation = em.find(OperationReservation.class, run.getId());
        if (!stopped) {
            if (reservation != null && "REQUIRES_INSPECTION".equals(run.getState()))
                reservation.markUncertain();
            return;
        }
        if (reservation != null) em.remove(reservation);
        var job = em.find(OperationJob.class, run.getJobId());
        JobStatus outcome =
                switch (run.getState()) {
                    case "SUCCEEDED" -> JobStatus.SUCCEEDED;
                    case "STOPPED" -> JobStatus.CANCELLED;
                    default -> JobStatus.FAILED;
                };
        job.reconcileNonRetryableResult(
                outcome,
                LocalDateTime.now(),
                "WORKLOAD_" + run.getState(),
                reason == null ? "모의 테스트 작업 종료 확인" : reason);
    }

    private View create(
            DatabaseCluster cluster, String id, Kind kind, JsonNode spec, String previewId) {
        if (cluster.getProxyRuntimeId() == null) throw conflict("클러스터 쓰기 엔드포인트가 준비되지 않았습니다.");
        var host = em.find(ManagedHost.class, cluster.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        if (host == null || host.getDaemonIdentity() == null)
            throw conflict("Docker 호스트가 확인되지 않았습니다.");
        long active =
                em.createQuery(
                                "select count(w) from WorkloadRun w where w.clusterId=:id and"
                                        + " w.runtimeStopped=false",
                                Long.class)
                        .setParameter("id", cluster.getId())
                        .getSingleResult();
        if (active != 0) throw conflict("실행 또는 종료 미확인 작업이 있습니다. 해당 작업의 종료 확인이 필요합니다.");
        var primary = em.find(InstanceDeployment.class, cluster.getPrimaryInstanceId());
        if (primary == null
                || primary.getCredentialRef() == null
                || em.find(ProvisioningCredential.class, primary.getCredentialRef()) == null)
            throw conflict("클러스터 서비스 계정이 등록되지 않았습니다.");
        boolean read = "SELECT".equals(spec.path("operation").asText());
        String credentialRef = read ? cluster.getReadCredentialRef() : primary.getCredentialRef();
        if (credentialRef == null || em.find(ProvisioningCredential.class, credentialRef) == null)
            throw conflict("클러스터 조회 계정이 등록되지 않았습니다.");
        WorkloadTarget.validate(em, cluster, spec);
        reserve(id, cluster, host);
        var now = Instant.now();
        int duration =
                kind == Kind.RUN ? spec.path("options").path("durationSeconds").intValue() : 0;
        var deadline = now.plusSeconds(PREPARATION_SECONDS + duration);
        var job =
                OperationJob.createNonRetryable(
                        JobType.WORKLOAD,
                        cluster.getPrimaryDatabaseId(),
                        "operator",
                        id,
                        id,
                        LocalDateTime.now());
        job.start(
                "workload-agent",
                LocalDateTime.now(),
                LocalDateTime.now()
                        .plusSeconds(PREPARATION_SECONDS + duration + JOB_REPORT_GRACE_SECONDS));
        em.persist(job);
        em.flush();
        var run =
                new WorkloadRun(
                        id,
                        cluster.getId(),
                        host.getId(),
                        job.getId(),
                        credentialRef,
                        cluster.getTopologyVersion(),
                        kind,
                        spec.toString(),
                        previewId,
                        now,
                        deadline);
        em.persist(run);
        return view(run);
    }

    private void reserve(String id, DatabaseCluster cluster, ManagedHost host) {
        var reservations =
                em.createQuery(
                                "select r from OperationReservation r where r.hostId=:id",
                                OperationReservation.class)
                        .setParameter("id", host.getId())
                        .getResultList();
        boolean retiring =
                reservations.stream()
                        .anyMatch(
                                reservation ->
                                        Objects.equals(
                                                        reservation.getTargetId(),
                                                        cluster.getPrimaryInstanceId())
                                                && (reservation.getKind() == OperationKind.RETIRE
                                                        || reservation.getKind()
                                                                == OperationKind.UNKNOWN));
        if (retiring) throw conflict("대상 인스턴스의 자원 회수 또는 미확정 관리 작업을 먼저 확인하세요.");
        var used =
                new ResourceRequirements(
                        reservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                        reservations.stream().mapToLong(OperationReservation::getMemoryBytes).sum(),
                        reservations.stream()
                                .mapToLong(OperationReservation::getStorageBytes)
                                .sum());
        var budget =
                new ResourceRequirements(
                        host.getCpuBudget(),
                        host.getMemoryBudgetBytes(),
                        host.getStorageBudgetBytes());
        if (!RUNNER_RESOURCES.fits(budget, used))
            throw conflict("호스트 CPU·메모리·디스크 예약 예산이 부족하거나 미설정입니다.");
        em.persist(
                new OperationReservation(
                        id,
                        host.getId(),
                        cluster.getPrimaryInstanceId(),
                        OperationKind.WORKLOAD,
                        RUNNER_RESOURCES));
    }

    private View duplicate(
            WorkloadRun run, String clusterId, Kind kind, JsonNode spec, String previewId) {
        if (!run.getClusterId().equals(clusterId)
                || run.getKind() != kind
                || !parse(run.getSpecJson()).equals(spec)
                || !Objects.equals(run.getPreviewId(), previewId))
            throw conflict("같은 요청 ID의 실행 명세가 다릅니다.");
        return view(run);
    }

    View view(WorkloadRun run) {
        boolean overdue =
                !run.isRuntimeStopped()
                        && Instant.now()
                                .isAfter(
                                        run.getDeadline()
                                                .plusSeconds(WorkloadRun.REPORT_GRACE_SECONDS));
        return new View(
                run.getId(),
                run.getClusterId(),
                run.getJobId(),
                run.getKind(),
                overdue ? "REQUIRES_INSPECTION" : run.getState(),
                run.getCreatedAt(),
                run.getUpdatedAt(),
                run.getDeadline(),
                run.isStopRequested() || overdue,
                run.isRuntimeStopped(),
                overdue ? "Runner 종료 또는 최종 결과 미확인" : run.getReason(),
                parse(run.getSpecJson()),
                parse(run.getResultJson()));
    }

    JsonNode parse(String value) {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("저장된 실행 명세를 해석할 수 없습니다.");
        }
    }

    private WorkloadRun require(String id) {
        if (id == null) throw bad("작업 ID가 필요합니다.");
        var run = em.find(WorkloadRun.class, id);
        if (run == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "모의 테스트 작업이 없습니다.");
        return run;
    }

    private DatabaseCluster requireCluster(String id) {
        if (id == null) throw bad("클러스터가 필요합니다.");
        var cluster = em.find(DatabaseCluster.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (cluster == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "클러스터가 없습니다.");
        return cluster;
    }

    private void validateId(String id) {
        try {
            if (id == null || !UUID.fromString(id).toString().equals(id))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw bad("UUID 요청 ID가 필요합니다.");
        }
    }

    private void validateSpec(JsonNode spec, Kind kind) {
        try {
            WorkloadSpecValidator.validate(spec, kind);
        } catch (IllegalArgumentException invalid) {
            throw bad(invalid.getMessage());
        }
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
