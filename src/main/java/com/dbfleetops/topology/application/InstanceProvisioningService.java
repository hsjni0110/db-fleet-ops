package com.dbfleetops.topology.application;

import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

@Service
@Transactional
public class InstanceProvisioningService {
    public static final String PROFILE = "mysql-8.4.13";
    public static final String IMAGE =
            "mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";
    private final EntityManager em;
    private final CredentialCipher cipher;
    private final ObjectMapper json;

    public InstanceProvisioningService(
            EntityManager em, CredentialCipher cipher, ObjectMapper json) {
        this.em = em;
        this.cipher = cipher;
        this.json = json;
    }

    public record Create(
            String requestId,
            String hostId,
            String profileId,
            String databaseName,
            String credentialRef) {}

    public record View(
            String instanceId,
            String hostId,
            Long databaseId,
            Long jobId,
            Long retireJobId,
            String state,
            String serverUuid,
            String volumeId,
            String runtimeId,
            String internalHost,
            Integer publishedPort,
            String serviceUsername,
            String reason) {}

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private void uuid(String id) {
        try {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (Exception e) {
            throw bad("요청 ID는 표준 UUID여야 합니다.");
        }
    }

    private ManagedHost host(String id) {
        if (id == null) throw bad("호스트가 필요합니다.");
        var h = em.find(ManagedHost.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (h == null || h.getDaemonIdentity() == null) throw bad("Docker 식별이 확인된 호스트가 필요합니다.");
        return h;
    }

    public String credential(String username, String password) {
        if (username == null
                || !username.matches("[a-z][a-z0-9_]{0,31}")
                || Set.of("root", "fleetops_admin", "mysql").contains(username))
            throw bad("서비스 사용자 이름이 올바르지 않습니다.");
        if (password == null
                || password.length() < 12
                || password.length() > 128
                || password.chars().anyMatch(c -> c < 32))
            throw bad("비밀번호는 제어문자 없는 12~128자여야 합니다.");
        var c = new ProvisioningCredential(username, cipher.encrypt(password));
        em.persist(c);
        return c.getId();
    }

    public View create(Create r) {
        if (!PROFILE.equals(r.profileId())) throw bad("허용되지 않은 이미지 프로필입니다.");
        uuid(r.requestId());
        if (r.databaseName() == null
                || !r.databaseName().matches("[a-z][a-z0-9_]{0,63}")
                || Set.of("mysql", "sys", "information_schema", "performance_schema")
                        .contains(r.databaseName())) throw bad("업무 스키마 이름이 올바르지 않습니다.");
        var h = host(r.hostId());
        var existing =
                em.find(InstanceDeployment.class, r.requestId(), LockModeType.PESSIMISTIC_WRITE);
        if (existing != null) {
            var db = em.find(ManagedDatabase.class, existing.getDatabaseId());
            if (!Objects.equals(existing.getHostId(), r.hostId())
                    || !Objects.equals(existing.getProfileId(), r.profileId())
                    || !Objects.equals(existing.getCredentialRef(), r.credentialRef())
                    || !db.getDatabaseName().equals(r.databaseName()))
                throw conflict("같은 요청 ID에 다른 내용을 사용할 수 없습니다.");
            return view(existing);
        }
        if (r.credentialRef() == null
                || em.find(ProvisioningCredential.class, r.credentialRef()) == null)
            throw bad("서비스 계정 참조가 없습니다.");
        var db =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                r.databaseName(),
                                "fleetops-db-" + r.requestId(),
                                3306,
                                r.databaseName(),
                                DatabaseEngine.MYSQL,
                                "managed",
                                null,
                                null,
                                null));
        db.assignAgent(h.getAgentId());
        db.linkInstance(r.requestId());
        db.deactivate();
        em.persist(db);
        em.flush();
        byte[] secret = new byte[32];
        new java.security.SecureRandom().nextBytes(secret);
        em.persist(
                new DatabaseCredential(
                        db.getId(),
                        "fleetops_admin",
                        cipher.encrypt(
                                Base64.getUrlEncoder().withoutPadding().encodeToString(secret))));
        var job =
                OperationJob.create(
                        JobType.INSTANCE_PROVISION,
                        db.getId(),
                        "operator",
                        r.requestId(),
                        r.requestId(),
                        LocalDateTime.now());
        em.persist(job);
        em.flush();
        var deployment =
                new InstanceDeployment(
                        r.requestId(),
                        h.getId(),
                        r.profileId(),
                        r.credentialRef(),
                        db.getId(),
                        job.getId());
        em.persist(deployment);
        // 실제 자원이 생기기 전에도 고정된 볼륨 식별을 남겨 실패 자원을 추적한다.
        var volume =
                new ManagedVolume(
                        r.requestId(),
                        h.getId(),
                        r.requestId(),
                        "fleetops-volume-" + r.requestId());
        volume.requireInspection();
        em.persist(volume);
        return view(deployment);
    }

    public Object hosts() {
        return em
                .createQuery("select h from ManagedHost h", ManagedHost.class)
                .getResultList()
                .stream()
                .map(
                        h ->
                                Map.of(
                                        "hostId",
                                        h.getId(),
                                        "agentId",
                                        h.getAgentId(),
                                        "cpuBudget",
                                        h.getCpuBudget(),
                                        "memoryBudgetBytes",
                                        h.getMemoryBudgetBytes(),
                                        "storageBudgetBytes",
                                        h.getStorageBudgetBytes()))
                .toList();
    }

    public Object profiles() {
        return List.of(
                Map.of(
                        "id",
                        PROFILE,
                        "image",
                        IMAGE,
                        "cpu",
                        1,
                        "memoryBytes",
                        1073741824L,
                        "storageBytes",
                        10737418240L));
    }

    public List<View> list() {
        return em
                .createQuery("select d from InstanceDeployment d", InstanceDeployment.class)
                .getResultList()
                .stream()
                .map(this::view)
                .toList();
    }

    public View view(String id) {
        var d = em.find(InstanceDeployment.class, id);
        if (d == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return view(d);
    }

    private View view(InstanceDeployment d) {
        var db = em.find(ManagedDatabase.class, d.getDatabaseId());
        var c = em.find(ProvisioningCredential.class, d.getCredentialRef());
        var job =
                em.find(
                        OperationJob.class,
                        d.getRetireJobId() != null ? d.getRetireJobId() : d.getJobId());
        String state = d.getState(), reason = d.getReason();
        if (job != null
                && (job.getStatus() == JobStatus.FAILED
                        || job.getStatus() == JobStatus.CANCELLED
                        || job.getStatus() == JobStatus.TIMED_OUT)
                && Set.of("PROVISIONING", "RETIRING").contains(state)) {
            state = "OPERATION_BLOCKED".equals(job.getResultCode()) ? "BLOCKED" : "QUARANTINED";
            reason = job.getResultMessage();
        }
        return new View(
                d.getId(),
                d.getHostId(),
                d.getDatabaseId(),
                d.getJobId(),
                d.getRetireJobId(),
                state,
                d.getServerUuid(),
                d.getId(),
                d.getRuntimeId(),
                db.getHost(),
                d.getPublishedPort(),
                c.getUsername(),
                reason);
    }

    public View retire(String id, String requestId, boolean retain, String expected) {
        uuid(requestId);
        if (!retain) throw bad("이 단계에서는 데이터 볼륨을 보존해야 합니다.");
        if (!em.createQuery(
                        "select c from DatabaseCluster c where c.primaryInstanceId=:id",
                        DatabaseCluster.class)
                .setParameter("id", id)
                .getResultList()
                .isEmpty()) {
            throw conflict("클러스터 Primary는 단일 인스턴스 정리 경로로 제거할 수 없습니다.");
        }
        var initial = em.find(InstanceDeployment.class, id);
        if (initial == null) throw conflict("관리형 구축 자원만 정리할 수 있습니다.");
        var db =
                em.find(
                        ManagedDatabase.class,
                        initial.getDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var d = em.find(InstanceDeployment.class, id, LockModeType.PESSIMISTIC_WRITE);
        host(d.getHostId());
        if (!Objects.equals(db.getInstanceId(), d.getId())) throw conflict("정리 대상 연결이 변경되었습니다.");
        if (requestId.equals(d.getRetireRequestId())) return view(d);
        if (!d.getState().equals(expected)
                || !Set.of("AVAILABLE", "QUARANTINED").contains(expected)
                || d.getRuntimeId() == null) throw conflict("정리 대상 상태 또는 실행 식별을 확인해야 합니다.");
        if (!activeReservations(id).isEmpty()) throw conflict("진행 또는 종료 불명 작업이 있어 정리할 수 없습니다.");
        boolean wasActive = db.getStatus() == DatabaseStatus.ACTIVE;
        if (wasActive) db.deactivate();
        var job =
                OperationJob.create(
                        JobType.INSTANCE_RETIRE,
                        db.getId(),
                        "operator",
                        requestId,
                        id,
                        LocalDateTime.now());
        em.persist(job);
        em.flush();
        d.retiring(job.getId(), requestId, wasActive);
        return view(d);
    }

    public void cancelBeforeExecution(OperationJob job, List<OperationTask> tasks) {
        if (job.getJobType() != JobType.INSTANCE_RETIRE
                || tasks.stream().anyMatch(t -> t.getExecutionAttempt() != 0)) return;
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var d =
                em.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        // 선점 이력과 예약이 모두 없어야 외부 부작용 없는 취소로 확정한다.
        if (d == null
                || !"RETIRING".equals(d.getState())
                || !Objects.equals(d.getRetireJobId(), job.getId())
                || !Objects.equals(db.getInstanceId(), d.getId())
                || !activeReservations(d.getId()).isEmpty()) return;
        d.cancelUnstartedRetirement();
        if (d.isActiveBeforeRetirement()) db.activate();
    }

    private List<OperationReservation> activeReservations(String target) {
        return em.createQuery(
                        "select r from OperationReservation r where r.targetId=:target and"
                                + " r.retained=false",
                        OperationReservation.class)
                .setParameter("target", target)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
    }

    public void start(OperationJob job) {
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var d =
                em.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (d == null || !Objects.equals(db.getInstanceId(), d.getId()))
            throw conflict("구축 대상이 변경되었습니다.");
        if (!em.createQuery(
                        "select t from OperationTask t where t.operationJobId=:job",
                        OperationTask.class)
                .setParameter("job", job.getId())
                .getResultList()
                .isEmpty()) return;
        var h = host(d.getHostId());
        boolean creating = job.getJobType() == JobType.INSTANCE_PROVISION;
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("instanceId", d.getId());
        parameters.put("volumeId", d.getId());
        parameters.put("hostId", d.getHostId());
        parameters.put("commandId", d.getJobId().toString());
        parameters.put("databaseName", db.getDatabaseName());
        parameters.put("profileId", d.getProfileId());
        if (!creating) {
            parameters.put("runtimeId", d.getRuntimeId());
            parameters.put("expectedServerUuid", Objects.toString(d.getServerUuid(), ""));
        }
        var credential =
                em.createQuery(
                                "select c from DatabaseCredential c where c.databaseId=:db",
                                DatabaseCredential.class)
                        .setParameter("db", db.getId())
                        .getSingleResult();
        try {
            var task =
                    OperationTask.createForJob(
                            h.getAgentId(),
                            job.getId(),
                            credential.getId(),
                            creating
                                    ? OperationTaskType.MYSQL_INSTANCE_PROVISION
                                    : OperationTaskType.MYSQL_INSTANCE_RETIRE,
                            json.writeValueAsString(parameters));
            task.captureTarget(TopologyService.targetVersion(db), d.getId());
            em.persist(task);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("구축 명령 직렬화 실패", e);
        }
    }

    public String admit(OperationTask task, OperationJob job) {
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (db == null || db.getInstanceId() == null) return "구축 대상이 없습니다.";
        var d =
                em.find(
                        InstanceDeployment.class,
                        db.getInstanceId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (d == null) return "관리형 구축 기록이 없습니다.";
        var h = host(d.getHostId());
        boolean creating = task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_PROVISION;
        if (!Objects.equals(creating ? d.getJobId() : d.getRetireJobId(), job.getId())
                || !Objects.equals(h.getAgentId(), task.getAgentId())
                || !Objects.equals(db.getAssignedAgentId(), task.getAgentId())
                || !TopologyService.targetVersion(db).equals(task.getExpectedTopologyVersion())
                || !d.getId().equals(task.getExpectedInstanceId())) return "구축 명령 대상이 변경되었습니다.";
        if (!(creating ? "PROVISIONING" : "RETIRING").equals(d.getState()))
            return "실제 자원 상태 확인이 필요합니다.";
        var rows =
                em.createQuery(
                                "select r from OperationReservation r where r.hostId=:host or"
                                        + " r.targetId=:target",
                                OperationReservation.class)
                        .setParameter("host", h.getId())
                        .setParameter("target", d.getId())
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList();
        var usage = rows.stream().filter(r -> r.getHostId().equals(h.getId())).toList();
        var reserved =
                new Resources(
                        usage.stream().mapToDouble(OperationReservation::getCpu).sum(),
                        usage.stream()
                                .mapToLong(OperationReservation::getMemoryBytes)
                                .reduce(0, Math::addExact),
                        usage.stream()
                                .mapToLong(OperationReservation::getStorageBytes)
                                .reduce(0, Math::addExact));
        var request = creating ? new Resources(1, 1073741824L, 10737418240L) : Resources.NONE;
        var decision =
                new OperationGuard()
                        .evaluate(
                                new OperationIntent(
                                        creating ? Kind.RESTORE : Kind.RETIRE,
                                        h.getId(),
                                        d.getId(),
                                        task.getExpectedTopologyVersion(),
                                        "task-" + task.getId(),
                                        request),
                                new ResourceSnapshot(
                                        true,
                                        h.getId(),
                                        TopologyService.targetVersion(db),
                                        true,
                                        rows.stream()
                                                .filter(
                                                        r ->
                                                                r.getTargetId().equals(d.getId())
                                                                        && !r.isRetained())
                                                .map(
                                                        r ->
                                                                r.isUncertain()
                                                                        ? Kind.UNKNOWN
                                                                        : r.getKind())
                                                .toList(),
                                        new Resources(
                                                h.getCpuBudget(),
                                                h.getMemoryBudgetBytes(),
                                                h.getStorageBudgetBytes()),
                                        reserved));
        if (!decision.allowed()) return decision.reason();
        em.persist(
                new OperationReservation(
                        "task-" + task.getId(),
                        h.getId(),
                        d.getId(),
                        creating ? Kind.RESTORE : Kind.RETIRE,
                        request));
        return null;
    }

    public void result(OperationTask task, boolean verified) {
        var job =
                em.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var db =
                em.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var d =
                em.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (d == null) return;
        var reservation =
                em.find(
                        OperationReservation.class,
                        "task-" + task.getId(),
                        LockModeType.PESSIMISTIC_WRITE);
        String runtime = null;
        try {
            var data =
                    verified ? json.readTree(task.getResultPayloadJson()) : json.createObjectNode();
            runtime = data.path("runtimeId").asText();
            boolean targetUnchanged =
                    Objects.equals(db.getInstanceId(), d.getId())
                            && Objects.equals(
                                    TopologyService.targetVersion(db),
                                    task.getExpectedTopologyVersion());
            boolean success =
                    targetUnchanged
                            && verified
                            && !task.isCancellationRequested()
                            && !job.isCancellationRequested()
                            && data.path("verified").asBoolean()
                            && d.getId().equals(data.path("instanceId").asText())
                            && d.getHostId().equals(data.path("hostId").asText());
            if (task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_PROVISION && success) {
                String uuid = data.path("serverUuid").asText();
                UUID.fromString(uuid);
                int port = data.path("publishedPort").asInt();
                if (runtime.isBlank() || port < 1 || port > 65535)
                    throw new IllegalArgumentException();
                d.available(runtime, uuid, port);
                em.persist(DatabaseInstance.managed(d.getId(), d.getHostId(), runtime, uuid));
                db.activate();
                em.merge(
                        new ManagedVolume(
                                d.getId(),
                                d.getHostId(),
                                d.getId(),
                                "fleetops-volume-" + d.getId()));
                em.merge(
                        new InstanceObservation(
                                db.getId(),
                                d.getId(),
                                d.getHostId(),
                                TopologyService.targetVersion(db),
                                "UP",
                                Instant.now()));
                if (reservation != null) reservation.retain();
            } else if (task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_RETIRE
                    && success
                    && "STOPPED".equals(data.path("state").asText())) {
                d.stopped();
                if (reservation != null) em.remove(reservation);
                // 데이터 볼륨이 남으므로 디스크 예산은 반환하지 않는다.
                for (var r :
                        em.createQuery(
                                        "select r from OperationReservation r where"
                                                + " r.targetId=:target and r.retained=true",
                                        OperationReservation.class)
                                .setParameter("target", d.getId())
                                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                                .getResultList()) r.releaseCompute();
            } else throw new IllegalArgumentException();
            if (job.getStatus() == JobStatus.RUNNING)
                job.succeed(LocalDateTime.now(), "인스턴스 검증 완료");
            return;
        } catch (Exception e) {
            d.quarantine(runtime, "실행 또는 초기화 검증 미완료 · 자원과 작업 기록 확인 필요");
            if (reservation != null) reservation.markUncertain();
            if (job.getStatus() == JobStatus.RUNNING && !job.isCancellationRequested())
                job.fail(LocalDateTime.now(), "INSTANCE_REQUIRES_INSPECTION", d.getReason());
        }
    }
}
