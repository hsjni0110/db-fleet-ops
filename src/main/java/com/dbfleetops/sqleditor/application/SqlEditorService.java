package com.dbfleetops.sqleditor.application;

import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.workflow.domain.*;
import com.dbfleetops.sqleditor.domain.SqlExecution;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.*;

import jakarta.persistence.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** 등록된 현재 인스턴스에 SQL 실행권을 예약하고 민감한 SQL·결과를 암호화해 보존합니다. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class SqlEditorService {
    private static final int MAX_SQL_BYTES = 65536;
    private static final int MAX_RESULT_BYTES = 2 * 1024 * 1024;
    private final EntityManager em;
    private final CredentialCipher cipher;
    private final ObjectMapper json;

    public SqlEditorService(EntityManager em, CredentialCipher cipher, ObjectMapper json) {
        this.em = em;
        this.cipher = cipher;
        this.json = json;
    }

    public record Target(
            Long databaseId,
            String name,
            String databaseName,
            String instanceId,
            String hostId,
            String serverUuid,
            String role,
            String serviceUsername) {}

    public record Request(
            String requestId, Long databaseId, String sql,
            String expectedInstanceId, String expectedServerUuid) {}

    public record View(
            String id,
            Long databaseId,
            String instanceId,
            String serverUuid,
            String state,
            Instant createdAt,
            Instant deadline,
            boolean runtimeStopped,
            JsonNode result) {}

    @Transactional(readOnly = true)
    public List<Target> targets() {
        var result = new ArrayList<Target>();
        for (var database :
                em.createQuery(
                                "select d from ManagedDatabase d order by d.name",
                                ManagedDatabase.class)
                        .getResultList()) {
            var deployment = deployment(database);
            if (deployment == null) continue;
            var credential = em.find(ProvisioningCredential.class, deployment.getCredentialRef());
            if (credential == null) continue;
            var cluster = cluster(database.getId(), false);
            if (cluster != null && !deployment.getId().equals(cluster.getPrimaryInstanceId()))
                continue;
            result.add(
                    new Target(
                            database.getId(),
                            database.getName(),
                            database.getDatabaseName(),
                            deployment.getId(),
                            deployment.getHostId(),
                            deployment.getServerUuid(),
                            cluster == null ? "Standalone" : "Primary",
                            credential.getUsername()));
        }
        return result;
    }

    public View execute(Request request) {
        validate(request);
        var previous = em.find(SqlExecution.class, request.requestId());
        if (previous != null) return duplicate(previous, request);
        var database = requireDatabase(request.databaseId());
        var cluster = cluster(database.getId(), true);
        var deployment = deployment(database);
        if (deployment == null) throw conflict("현재 관리형 인스턴스를 확인할 수 없습니다.");
        var host =
                em.find(ManagedHost.class, deployment.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        if (host == null || host.getAgentId() == null) throw conflict("호스트 Agent가 등록되지 않았습니다.");
        em.refresh(database);
        em.refresh(deployment);
        if (!"AVAILABLE".equals(deployment.getState())) throw conflict("대상 인스턴스가 관리 작업 중입니다.");
        if (!deployment.getId().equals(database.getInstanceId())
                || cluster != null && !deployment.getId().equals(cluster.getPrimaryInstanceId()))
            throw conflict("현재 Primary가 변경됐습니다. 대상을 다시 선택하세요.");
        var existing = em.find(SqlExecution.class, request.requestId());
        if (existing != null) return duplicate(existing, request);
        if (!deployment.getId().equals(request.expectedInstanceId())
                || !deployment.getServerUuid().equals(request.expectedServerUuid()))
            throw conflict("실행 대상이 변경됐습니다. 대상 새로고침 후 인스턴스와 UUID를 확인하고 직접 다시 선택하세요. SQL도 다시 확인한 뒤 실행하세요.");
        reserve(request.requestId(), deployment);
        var credential = em.find(ProvisioningCredential.class, deployment.getCredentialRef());
        if (credential == null) throw conflict("관리형 서비스 계정이 없습니다.");
        var execution =
                new SqlExecution(
                        request.requestId(),
                        database.getId(),
                        cluster == null ? null : cluster.getId(),
                        cluster == null ? 0 : cluster.getTopologyVersion(),
                        host.getId(),
                        deployment.getId(),
                        deployment.getRuntimeId(),
                        deployment.getServerUuid(),
                        database.getDatabaseName(),
                        credential.getUsername(),
                        cipher.encrypt(request.sql()),
                        Instant.now());
        em.persist(execution);
        return view(execution);
    }

    public View get(String id) {
        return view(require(id));
    }

    SqlExecution lock(String id) {
        var execution = require(id);
        if (execution.getClusterId() != null)
            em.find(
                    DatabaseCluster.class,
                    execution.getClusterId(),
                    LockModeType.PESSIMISTIC_WRITE);
        em.find(ManagedHost.class, execution.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        em.refresh(execution, LockModeType.PESSIMISTIC_WRITE);
        return execution;
    }

    boolean targetCurrent(SqlExecution execution) {
        var database = em.find(ManagedDatabase.class, execution.getDatabaseId());
        if (database == null
                || !Objects.equals(database.getInstanceId(), execution.getInstanceId()))
            return false;
        var deployment = deployment(database);
        if (deployment == null
                || !Objects.equals(deployment.getRuntimeId(), execution.getRuntimeId())
                || !Objects.equals(deployment.getServerUuid(), execution.getServerUuid()))
            return false;
        if (execution.getClusterId() == null) return true;
        var cluster = em.find(DatabaseCluster.class, execution.getClusterId());
        return cluster != null
                && cluster.getTopologyVersion() == execution.getTopologyVersion()
                && Objects.equals(cluster.getPrimaryInstanceId(), execution.getInstanceId());
    }

    void report(
            SqlExecution execution, long sequence, String state, boolean stopped, JsonNode result) {
        if (result == null
                || !result.isObject()
                || result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES)
            throw bad("SQL 실행 결과가 없거나 크기 제한을 초과했습니다.");
        boolean accepted;
        try {
            accepted =
                    execution.report(sequence, state, stopped, cipher.encrypt(result.toString()));
        } catch (IllegalArgumentException invalid) {
            throw bad(invalid.getMessage());
        }
        if (!accepted) return;
        if (!stopped) {
            var reservation = em.find(OperationReservation.class, execution.getId());
            if (reservation != null && "REQUIRES_INSPECTION".equals(execution.getState()))
                reservation.markUncertain();
            return;
        }
        if (targetCurrent(execution)) updateAccountPolicy(execution, result);
        var reservation = em.find(OperationReservation.class, execution.getId());
        if (reservation != null) em.remove(reservation);
    }

    private void updateAccountPolicy(SqlExecution execution, JsonNode result) {
        if (result.has("executionStarted") && !result.path("executionStarted").asBoolean()) return;
        var grants = result.path("serviceGrants");
        // 결과 미확정 또는 권한 조회 실패를 이전의 정상 정책으로 숨기지 않습니다.
        boolean compatible =
                grants.isArray()
                        && !grants.isEmpty()
                        && result.path("haCompatible").asBoolean(false)
                        && !"REQUIRES_INSPECTION".equals(execution.getState());
        var policy = em.find(ServiceAccountPolicy.class, execution.getDatabaseId());
        if (policy == null) {
            policy = new ServiceAccountPolicy(execution.getDatabaseId());
            em.persist(policy);
        }
        String grantsJson = grants.isArray() ? grants.toString() : "[]";
        boolean changed =
                policy.isCompatible() != compatible
                        || !Objects.equals(policy.getGrantsJson(), grantsJson);
        policy.observed(execution.getId(), grantsJson, compatible);
        if (changed && execution.getClusterId() != null) {
            var cluster = em.find(DatabaseCluster.class, execution.getClusterId());
            if (cluster != null) cluster.changed();
        }
    }

    String sql(SqlExecution execution) {
        return cipher.decrypt(execution.getEncryptedSql());
    }

    View view(SqlExecution execution) {
        boolean overdue =
                !execution.isRuntimeStopped()
                        && Instant.now().isAfter(execution.getDeadline().plusSeconds(15));
        return new View(
                execution.getId(),
                execution.getDatabaseId(),
                execution.getInstanceId(),
                execution.getServerUuid(),
                overdue ? "REQUIRES_INSPECTION" : execution.getState(),
                execution.getCreatedAt(),
                execution.getDeadline(),
                execution.isRuntimeStopped(),
                parse(execution.getEncryptedResult()));
    }

    private JsonNode parse(String encrypted) {
        if (encrypted == null) return json.createObjectNode();
        try {
            return json.readTree(cipher.decrypt(encrypted));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("SQL 결과 형식이 올바르지 않습니다.");
        }
    }

    private void reserve(String id, InstanceDeployment deployment) {
        var active =
                em.createQuery(
                                "select r from OperationReservation r where r.hostId=:host and"
                                        + " r.targetId=:target",
                                OperationReservation.class)
                        .setParameter("host", deployment.getHostId())
                        .setParameter("target", deployment.getId())
                        .getResultList();
        boolean conflict =
                active.stream()
                        .anyMatch(
                                r ->
                                        (!r.isRetained() || r.isUncertain())
                                                && r.getKind() != OperationKind.OBSERVE
                                                && r.getKind() != OperationKind.DIAGNOSE
                                                && r.getKind() != OperationKind.WORKLOAD);
        if (conflict) throw conflict("대상에 진행 중이거나 종료 미확인인 관리 작업이 있습니다.");
        em.persist(
                new OperationReservation(
                        id,
                        deployment.getHostId(),
                        deployment.getId(),
                        OperationKind.CONFIGURE,
                        ResourceRequirements.NONE));
    }

    private InstanceDeployment deployment(ManagedDatabase database) {
        if (database.getInstanceId() == null) return null;
        var instance = em.find(DatabaseInstance.class, database.getInstanceId());
        var deployment = em.find(InstanceDeployment.class, database.getInstanceId());
        return instance != null
                        && "FLEETOPS_MANAGED".equals(instance.getOwnership())
                        && deployment != null
                        && "AVAILABLE".equals(deployment.getState())
                        && deployment.getRuntimeId() != null
                        && deployment.getServerUuid() != null
                ? deployment
                : null;
    }

    private DatabaseCluster cluster(Long databaseId, boolean lock) {
        var query =
                em.createQuery(
                                "select c from DatabaseCluster c where c.primaryDatabaseId=:id",
                                DatabaseCluster.class)
                        .setParameter("id", databaseId);
        if (lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultStream().findFirst().orElse(null);
    }

    private View duplicate(SqlExecution execution, Request request) {
        if (!execution.getDatabaseId().equals(request.databaseId())
                || !execution.getInstanceId().equals(request.expectedInstanceId())
                || !execution.getServerUuid().equals(request.expectedServerUuid())
                || !sql(execution).equals(request.sql()))
            throw conflict("같은 요청 ID에 다른 SQL이나 실행 대상을 사용할 수 없습니다.");
        return view(execution);
    }

    private void validate(Request request) {
        if (request == null
                || request.databaseId() == null
                || request.expectedInstanceId() == null
                || request.expectedInstanceId().isBlank()
                || request.expectedServerUuid() == null
                || request.expectedServerUuid().isBlank()
                || request.sql() == null
                || request.sql().isBlank()
                || request.sql().getBytes(StandardCharsets.UTF_8).length > MAX_SQL_BYTES)
            throw bad("DB, 확인한 인스턴스 ID·UUID와 64KiB 이하 SQL이 필요합니다.");
        try {
            if (!UUID.fromString(request.requestId()).toString().equals(request.requestId()))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw bad("UUID 요청 ID가 필요합니다.");
        }
    }

    private ManagedDatabase requireDatabase(Long id) {
        var database = em.find(ManagedDatabase.class, id);
        if (database == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DB를 찾을 수 없습니다.");
        return database;
    }

    private SqlExecution require(String id) {
        var execution = em.find(SqlExecution.class, id);
        if (execution == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "SQL 실행을 찾을 수 없습니다.");
        return execution;
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
