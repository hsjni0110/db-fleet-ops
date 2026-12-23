package com.dbfleetops.topology.application;

import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.domain.DatabaseRegistration;
import com.dbfleetops.operation.job.domain.*;
import com.dbfleetops.operation.task.domain.*;
import com.dbfleetops.operation.workflow.application.service.OperationGuard;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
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
    private static final int MYSQL_PORT = 3306;
    private static final int ADMIN_SECRET_BYTES = 32;
    private static final int PROFILE_CPU = 1;
    private static final long PROFILE_MEMORY_BYTES = 1_073_741_824L;
    private static final long PROFILE_STORAGE_BYTES = 10_737_418_240L;
    private final EntityManager entityManager;
    private final CredentialCipher cipher;
    private final ObjectMapper objectMapper;

    public InstanceProvisioningService(
            EntityManager entityManager, CredentialCipher cipher, ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.cipher = cipher;
        this.objectMapper = objectMapper;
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

    private void validateRequestId(String id) {
        try {
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (Exception e) {
            throw bad("요청 ID는 표준 UUID여야 합니다.");
        }
    }

    private ManagedHost lockVerifiedHost(String id) {
        if (id == null) throw bad("호스트가 필요합니다.");
        var managedHost = entityManager.find(ManagedHost.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (managedHost == null || managedHost.getDaemonIdentity() == null)
            throw bad("Docker 식별이 확인된 호스트가 필요합니다.");
        return managedHost;
    }

    /** 서비스 계정을 검증하고 암호화해 저장한 뒤 구축 요청용 참조를 반환한다. */
    public String credential(String username, String password) {
        if (username == null
                || !username.matches("[a-z][a-z0-9_]{0,31}")
                || Set.of("root", "fleetops_admin", "mysql").contains(username))
            throw bad("서비스 사용자 이름이 올바르지 않습니다.");
        if (password == null
                || password.length() < 12
                || password.length() > 128
                || password.chars().anyMatch(character -> character < 32))
            throw bad("비밀번호는 제어문자 없는 12~128자여야 합니다.");
        var credential = new ProvisioningCredential(username, cipher.encrypt(password));
        entityManager.persist(credential);
        return credential.getId();
    }

    /** 구축을 비동기로 접수한다. 같은 요청 ID와 내용은 기존 접수 결과를 반환한다. */
    public View create(Create request) {
        validateCreateRequest(request);
        var managedHost = lockVerifiedHost(request.hostId());
        var existing =
                entityManager.find(
                        InstanceDeployment.class,
                        request.requestId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (existing != null) {
            var database = entityManager.find(ManagedDatabase.class, existing.getDatabaseId());
            if (!Objects.equals(existing.getHostId(), request.hostId())
                    || !Objects.equals(existing.getProfileId(), request.profileId())
                    || !Objects.equals(existing.getCredentialRef(), request.credentialRef())
                    || !database.getDatabaseName().equals(request.databaseName()))
                throw conflict("같은 요청 ID에 다른 내용을 사용할 수 없습니다.");
            return view(existing);
        }
        if (request.credentialRef() == null
                || entityManager.find(ProvisioningCredential.class, request.credentialRef())
                        == null) throw bad("서비스 계정 참조가 없습니다.");
        var database = registerInactiveDatabase(request, managedHost);
        var job =
                OperationJob.create(
                        JobType.INSTANCE_PROVISION,
                        database.getId(),
                        "operator",
                        request.requestId(),
                        request.requestId(),
                        LocalDateTime.now());
        entityManager.persist(job);
        entityManager.flush();
        var deployment =
                new InstanceDeployment(
                        request.requestId(),
                        managedHost.getId(),
                        request.profileId(),
                        request.credentialRef(),
                        database.getId(),
                        job.getId());
        entityManager.persist(deployment);
        recordPendingVolume(request, managedHost);
        return view(deployment);
    }

    private void validateCreateRequest(Create request) {
        if (!PROFILE.equals(request.profileId())) throw bad("허용되지 않은 이미지 프로필입니다.");
        validateRequestId(request.requestId());
        if (request.databaseName() == null
                || !request.databaseName().matches("[a-z][a-z0-9_]{0,63}")
                || Set.of("mysql", "sys", "information_schema", "performance_schema")
                        .contains(request.databaseName())) throw bad("업무 스키마 이름이 올바르지 않습니다.");
    }

    private ManagedDatabase registerInactiveDatabase(Create request, ManagedHost managedHost) {
        var database =
                ManagedDatabase.register(
                        new DatabaseRegistration(
                                request.databaseName(),
                                "fleetops-db-" + request.requestId(),
                                MYSQL_PORT,
                                request.databaseName(),
                                DatabaseEngine.MYSQL,
                                "managed",
                                null,
                                null,
                                null));
        database.assignAgent(managedHost.getAgentId());
        database.linkInstance(request.requestId());
        database.deactivate();
        entityManager.persist(database);
        entityManager.flush();
        byte[] secret = new byte[ADMIN_SECRET_BYTES];
        new java.security.SecureRandom().nextBytes(secret);
        entityManager.persist(
                new DatabaseCredential(
                        database.getId(),
                        "fleetops_admin",
                        cipher.encrypt(
                                Base64.getUrlEncoder().withoutPadding().encodeToString(secret))));
        return database;
    }

    private void recordPendingVolume(Create request, ManagedHost managedHost) {
        // 실제 자원이 생기기 전에도 고정된 볼륨 식별을 남겨 실패 자원을 추적한다.
        var volume =
                new ManagedVolume(
                        request.requestId(),
                        managedHost.getId(),
                        request.requestId(),
                        "fleetops-volume-" + request.requestId());
        volume.requireInspection();
        entityManager.persist(volume);
    }

    public record HostView(
            String hostId,
            Long agentId,
            double cpuBudget,
            long memoryBudgetBytes,
            long storageBudgetBytes) {}

    public record ProfileView(
            String id, String image, int cpu, long memoryBytes, long storageBytes) {}

    /** 구축 대상 호스트와 현재 설정된 자원 예산을 반환한다. */
    public List<HostView> hosts() {
        return entityManager
                .createQuery("select h from ManagedHost h", ManagedHost.class)
                .getResultList()
                .stream()
                .map(
                        managedHost ->
                                new HostView(
                                        managedHost.getId(),
                                        managedHost.getAgentId(),
                                        managedHost.getCpuBudget(),
                                        managedHost.getMemoryBudgetBytes(),
                                        managedHost.getStorageBudgetBytes()))
                .toList();
    }

    /** 허용된 이미지와 구축 시 예약하는 자원 크기를 반환한다. */
    public List<ProfileView> profiles() {
        return List.of(
                new ProfileView(
                        PROFILE, IMAGE, PROFILE_CPU, PROFILE_MEMORY_BYTES, PROFILE_STORAGE_BYTES));
    }

    /** 구축 및 정리 작업의 현재 상태 목록을 반환한다. */
    public List<View> list() {
        return entityManager
                .createQuery("select d from InstanceDeployment d", InstanceDeployment.class)
                .getResultList()
                .stream()
                .map(this::view)
                .toList();
    }

    /** 인스턴스와 마지막 작업 상태를 함께 반영한 조회 결과를 반환한다. */
    public View view(String id) {
        var deployment = entityManager.find(InstanceDeployment.class, id);
        if (deployment == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return view(deployment);
    }

    private View view(InstanceDeployment deployment) {
        var database = entityManager.find(ManagedDatabase.class, deployment.getDatabaseId());
        var credential =
                entityManager.find(ProvisioningCredential.class, deployment.getCredentialRef());
        var job =
                entityManager.find(
                        OperationJob.class,
                        deployment.getRetireJobId() != null
                                ? deployment.getRetireJobId()
                                : deployment.getJobId());
        String state = deployment.getState(), reason = deployment.getReason();
        if (job != null
                && (job.getStatus() == JobStatus.FAILED
                        || job.getStatus() == JobStatus.CANCELLED
                        || job.getStatus() == JobStatus.TIMED_OUT)
                && Set.of("PROVISIONING", "RETIRING").contains(state)) {
            state = "OPERATION_BLOCKED".equals(job.getResultCode()) ? "BLOCKED" : "QUARANTINED";
            reason = job.getResultMessage();
        }
        return new View(
                deployment.getId(),
                deployment.getHostId(),
                deployment.getDatabaseId(),
                deployment.getJobId(),
                deployment.getRetireJobId(),
                state,
                deployment.getServerUuid(),
                deployment.getId(),
                deployment.getRuntimeId(),
                database.getHost(),
                deployment.getPublishedPort(),
                credential.getUsername(),
                reason);
    }

    /** 데이터 볼륨을 보존하는 정리를 비동기로 접수하며 같은 요청 ID는 중복 접수하지 않는다. */
    public View retire(String id, String requestId, boolean retainVolume, String expectedState) {
        validateRequestId(requestId);
        if (!retainVolume) throw bad("이 단계에서는 데이터 볼륨을 보존해야 합니다.");
        if (!entityManager
                .createQuery(
                        "select c from DatabaseCluster c where c.primaryInstanceId=:id",
                        DatabaseCluster.class)
                .setParameter("id", id)
                .getResultList()
                .isEmpty()) {
            throw conflict("클러스터 Primary는 단일 인스턴스 정리 경로로 제거할 수 없습니다.");
        }
        var initial = entityManager.find(InstanceDeployment.class, id);
        if (initial == null) throw conflict("관리형 구축 자원만 정리할 수 있습니다.");
        var database =
                entityManager.find(
                        ManagedDatabase.class,
                        initial.getDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var deployment =
                entityManager.find(InstanceDeployment.class, id, LockModeType.PESSIMISTIC_WRITE);
        lockVerifiedHost(deployment.getHostId());
        if (!Objects.equals(database.getInstanceId(), deployment.getId()))
            throw conflict("정리 대상 연결이 변경되었습니다.");
        if (requestId.equals(deployment.getRetireRequestId())) return view(deployment);
        if (!deployment.getState().equals(expectedState)
                || !Set.of("AVAILABLE", "QUARANTINED").contains(expectedState)
                || deployment.getRuntimeId() == null)
            throw conflict("정리 대상 상태 또는 실행 식별을 확인해야 합니다.");
        if (!activeReservations(id).isEmpty()) throw conflict("진행 또는 종료 불명 작업이 있어 정리할 수 없습니다.");
        boolean wasActive = database.getStatus() == DatabaseStatus.ACTIVE;
        if (wasActive) database.deactivate();
        var job =
                OperationJob.create(
                        JobType.INSTANCE_RETIRE,
                        database.getId(),
                        "operator",
                        requestId,
                        id,
                        LocalDateTime.now());
        entityManager.persist(job);
        entityManager.flush();
        deployment.retiring(job.getId(), requestId, wasActive);
        return view(deployment);
    }

    /** 실행 시도와 활성 예약이 없는 정리만 취소하고 이전 활성 상태를 복구한다. */
    public void cancelBeforeExecution(OperationJob job, List<OperationTask> tasks) {
        if (job.getJobType() != JobType.INSTANCE_RETIRE
                || tasks.stream().anyMatch(t -> t.getExecutionAttempt() != 0)) return;
        var database =
                entityManager.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var deployment =
                entityManager.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        // 선점 이력과 예약이 모두 없어야 외부 부작용 없는 취소로 확정한다.
        if (deployment == null
                || !"RETIRING".equals(deployment.getState())
                || !Objects.equals(deployment.getRetireJobId(), job.getId())
                || !Objects.equals(database.getInstanceId(), deployment.getId())
                || !activeReservations(deployment.getId()).isEmpty()) return;
        deployment.cancelUnstartedRetirement();
        if (deployment.isActiveBeforeRetirement()) database.activate();
    }

    private List<OperationReservation> activeReservations(String target) {
        return entityManager
                .createQuery(
                        "select r from OperationReservation r where r.targetId=:target and"
                                + " r.retained=false",
                        OperationReservation.class)
                .setParameter("target", target)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
    }

    /** 행 잠금으로 대상을 확인한 뒤 비동기 실행 작업을 한 번만 생성한다. */
    public void start(OperationJob job) {
        var database =
                entityManager.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var deployment =
                entityManager.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (deployment == null || !Objects.equals(database.getInstanceId(), deployment.getId()))
            throw conflict("구축 대상이 변경되었습니다.");
        if (!entityManager
                .createQuery(
                        "select t from OperationTask t where t.operationJobId=:job",
                        OperationTask.class)
                .setParameter("job", job.getId())
                .getResultList()
                .isEmpty()) return;
        var managedHost = lockVerifiedHost(deployment.getHostId());
        boolean creating = job.getJobType() == JobType.INSTANCE_PROVISION;
        var parameters = taskParameters(database, deployment, creating);
        var credential =
                entityManager
                        .createQuery(
                                "select c from DatabaseCredential c where c.databaseId=:db",
                                DatabaseCredential.class)
                        .setParameter("db", database.getId())
                        .getSingleResult();
        try {
            var task =
                    OperationTask.createForJob(
                            managedHost.getAgentId(),
                            job.getId(),
                            credential.getId(),
                            creating
                                    ? OperationTaskType.MYSQL_INSTANCE_PROVISION
                                    : OperationTaskType.MYSQL_INSTANCE_RETIRE,
                            objectMapper.writeValueAsString(parameters));
            task.captureTarget(TopologyService.targetVersion(database), deployment.getId());
            entityManager.persist(task);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("구축 명령 직렬화 실패", e);
        }
    }

    private Map<String, Object> taskParameters(
            ManagedDatabase database, InstanceDeployment deployment, boolean creating) {
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("instanceId", deployment.getId());
        parameters.put("volumeId", deployment.getId());
        parameters.put("hostId", deployment.getHostId());
        parameters.put("commandId", deployment.getRuntimeCommandId());
        parameters.put("databaseName", database.getDatabaseName());
        parameters.put("profileId", deployment.getProfileId());
        if (!creating) {
            parameters.put("runtimeId", deployment.getRuntimeId());
            parameters.put("expectedServerUuid", Objects.toString(deployment.getServerUuid(), ""));
        }
        return parameters;
    }

    /** 대상과 예약을 잠근 상태에서 실행을 심사한다. 허용하면 예약하고 null을 반환한다. */
    public String admit(OperationTask task, OperationJob job) {
        var database =
                entityManager.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (database == null || database.getInstanceId() == null) return "구축 대상이 없습니다.";
        var deployment =
                entityManager.find(
                        InstanceDeployment.class,
                        database.getInstanceId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (deployment == null) return "관리형 구축 기록이 없습니다.";
        var managedHost = lockVerifiedHost(deployment.getHostId());
        boolean creating = task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_PROVISION;
        if (!Objects.equals(
                        creating ? deployment.getJobId() : deployment.getRetireJobId(), job.getId())
                || !Objects.equals(managedHost.getAgentId(), task.getAgentId())
                || !Objects.equals(database.getAssignedAgentId(), task.getAgentId())
                || !TopologyService.targetVersion(database)
                        .equals(task.getExpectedTopologyVersion())
                || !deployment.getId().equals(task.getExpectedInstanceId()))
            return "구축 명령 대상이 변경되었습니다.";
        if (!(creating ? "PROVISIONING" : "RETIRING").equals(deployment.getState()))
            return "실제 자원 상태 확인이 필요합니다.";
        var reservations =
                entityManager
                        .createQuery(
                                "select r from OperationReservation r where r.hostId=:host or"
                                        + " r.targetId=:target",
                                OperationReservation.class)
                        .setParameter("host", managedHost.getId())
                        .setParameter("target", deployment.getId())
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList();
        var reserved = reservedResources(reservations, managedHost);
        var requestedResources =
                creating
                        ? new ResourceRequirements(
                                PROFILE_CPU, PROFILE_MEMORY_BYTES, PROFILE_STORAGE_BYTES)
                        : ResourceRequirements.NONE;
        var decision =
                new OperationGuard()
                        .evaluate(
                                new OperationIntent(
                                        creating ? OperationKind.RESTORE : OperationKind.RETIRE,
                                        managedHost.getId(),
                                        deployment.getId(),
                                        task.getExpectedTopologyVersion(),
                                        "task-" + task.getId(),
                                        requestedResources),
                                reservationSnapshot(
                                        database, deployment, managedHost, reservations, reserved));
        if (!decision.allowed()) return decision.reason();
        entityManager.persist(
                new OperationReservation(
                        "task-" + task.getId(),
                        managedHost.getId(),
                        deployment.getId(),
                        creating ? OperationKind.RESTORE : OperationKind.RETIRE,
                        requestedResources));
        return null;
    }

    private ResourceSnapshot reservationSnapshot(
            ManagedDatabase database,
            InstanceDeployment deployment,
            ManagedHost managedHost,
            List<OperationReservation> reservations,
            ResourceRequirements reserved) {
        return new ResourceSnapshot(
                true,
                managedHost.getId(),
                TopologyService.targetVersion(database),
                true,
                reservations.stream()
                        .filter(
                                reservation ->
                                        reservation.getTargetId().equals(deployment.getId())
                                                && !reservation.isRetained())
                        .map(
                                reservation ->
                                        reservation.isUncertain()
                                                ? OperationKind.UNKNOWN
                                                : reservation.getKind())
                        .toList(),
                new ResourceRequirements(
                        managedHost.getCpuBudget(),
                        managedHost.getMemoryBudgetBytes(),
                        managedHost.getStorageBudgetBytes()),
                reserved);
    }

    private ResourceRequirements reservedResources(
            List<OperationReservation> reservations, ManagedHost managedHost) {
        var hostReservations =
                reservations.stream()
                        .filter(reservation -> reservation.getHostId().equals(managedHost.getId()))
                        .toList();
        return new ResourceRequirements(
                hostReservations.stream().mapToDouble(OperationReservation::getCpu).sum(),
                hostReservations.stream()
                        .mapToLong(OperationReservation::getMemoryBytes)
                        .reduce(0, Math::addExact),
                hostReservations.stream()
                        .mapToLong(OperationReservation::getStorageBytes)
                        .reduce(0, Math::addExact));
    }

    /** 에이전트 결과를 검증해 상태에 반영한다. 검증 또는 반영 실패는 자원을 격리하고 예약을 보존한다. */
    public void applyTaskResult(OperationTask task, boolean taskReportedSuccess) {
        var job =
                entityManager.find(
                        OperationJob.class,
                        task.getOperationJobId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var database =
                entityManager.find(
                        ManagedDatabase.class,
                        job.getTargetDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        var deployment =
                entityManager.find(
                        InstanceDeployment.class,
                        job.getRequestPayload(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (deployment == null) return;
        var reservation =
                entityManager.find(
                        OperationReservation.class,
                        "task-" + task.getId(),
                        LockModeType.PESSIMISTIC_WRITE);
        String runtime = null;
        try {
            var result =
                    InstanceTaskResult.parse(
                            objectMapper, task.getResultPayloadJson(), taskReportedSuccess);
            runtime = result.runtimeId();
            boolean targetUnchanged =
                    Objects.equals(database.getInstanceId(), deployment.getId())
                            && Objects.equals(
                                    TopologyService.targetVersion(database),
                                    task.getExpectedTopologyVersion());
            result.validate(
                    task.getTaskType(),
                    taskReportedSuccess,
                    targetUnchanged,
                    task.isCancellationRequested() || job.isCancellationRequested(),
                    deployment.getId(),
                    deployment.getHostId());
            if (task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_PROVISION) {
                applyProvisionedInstance(database, deployment, reservation, result);
            } else if (task.getTaskType() == OperationTaskType.MYSQL_INSTANCE_RETIRE) {
                applyRetiredInstance(deployment, reservation);
            } else throw new IllegalArgumentException();
            if (job.getStatus() == JobStatus.RUNNING)
                job.succeed(LocalDateTime.now(), "인스턴스 검증 완료");
        } catch (Exception e) {
            deployment.quarantine(runtime, "실행 또는 초기화 검증 미완료 · 자원과 작업 기록 확인 필요");
            if (reservation != null) reservation.markUncertain();
            if (job.getStatus() == JobStatus.RUNNING && !job.isCancellationRequested())
                job.fail(
                        LocalDateTime.now(),
                        "INSTANCE_REQUIRES_INSPECTION",
                        deployment.getReason());
        }
    }

    private void applyProvisionedInstance(
            ManagedDatabase database,
            InstanceDeployment deployment,
            OperationReservation reservation,
            InstanceTaskResult result) {
        String serverUuid = result.serverUuid();
        int port = result.publishedPort();
        deployment.available(result.runtimeId(), serverUuid, port);
        entityManager.persist(
                DatabaseInstance.managed(
                        deployment.getId(),
                        deployment.getHostId(),
                        result.runtimeId(),
                        serverUuid));
        database.activate();
        entityManager.merge(
                new ManagedVolume(
                        deployment.getId(),
                        deployment.getHostId(),
                        deployment.getId(),
                        "fleetops-volume-" + deployment.getId()));
        entityManager.merge(
                new InstanceObservation(
                        database.getId(),
                        deployment.getId(),
                        deployment.getHostId(),
                        TopologyService.targetVersion(database),
                        "UP",
                        Instant.now()));
        if (reservation != null) reservation.retain();
    }

    private void applyRetiredInstance(
            InstanceDeployment deployment, OperationReservation reservation) {
        deployment.stopped();
        if (reservation != null) entityManager.remove(reservation);
        // 데이터 볼륨이 남으므로 디스크 예산은 반환하지 않는다.
        for (var retainedReservation :
                entityManager
                        .createQuery(
                                "select r from OperationReservation r where"
                                        + " r.targetId=:target and r.retained=true",
                                OperationReservation.class)
                        .setParameter("target", deployment.getId())
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList()) retainedReservation.releaseCompute();
    }
}
