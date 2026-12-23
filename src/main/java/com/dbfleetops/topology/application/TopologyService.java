package com.dbfleetops.topology.application;

import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.infra.*;
import com.dbfleetops.topology.application.required.TopologyStore;
import com.dbfleetops.topology.domain.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Agent 호스트 등록, DB 관측과 복구 자원 식별을 관리하는 애플리케이션 경계입니다. */
@Service
@Transactional
public class TopologyService {
    private static final int MAX_DAEMON_IDENTITY_LENGTH = 200;
    private static final long OBSERVATION_MAX_AGE_SECONDS = 30;
    private static final long OBSERVATION_CLOCK_SKEW_SECONDS = 2;
    private static final long OBSERVATION_FRESHNESS_SECONDS = 15;
    private final AgentRepository agents;
    private final ManagedDatabaseRepository databases;
    private final DatabaseCredentialRepository credentials;
    private final CredentialCipher cipher;
    private final TopologyStore topology;

    public TopologyService(
            AgentRepository agents,
            ManagedDatabaseRepository databases,
            DatabaseCredentialRepository credentials,
            CredentialCipher cipher,
            TopologyStore topology) {
        this.agents = agents;
        this.databases = databases;
        this.credentials = credentials;
        this.cipher = cipher;
        this.topology = topology;
    }

    private void authenticate(Long agentId, String token) {
        if (token == null
                || !agents.findById(agentId)
                        .map(agent -> agent.matchesToken(token))
                        .orElse(false)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent 인증 실패");
        }
    }

    /** Agent를 인증하고 잠근 뒤 호스트를 등록합니다. 같은 Agent의 재요청은 기존 ID를 반환하며 daemon 변경·중복은 거절합니다. */
    public String bindHost(Long agentId, String token, String daemonIdentity) {
        authenticate(agentId, token);
        agents.findLockedById(agentId).orElseThrow();
        String identity =
                daemonIdentity == null || daemonIdentity.isBlank() ? null : daemonIdentity.trim();
        if (identity != null && identity.length() > MAX_DAEMON_IDENTITY_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "daemon 식별자 오류");
        }
        var existing = topology.findHostByAgentId(agentId);
        if (identity != null) {
            topology.findHostByDaemonIdentity(identity)
                    .ifPresent(
                            host -> {
                                if (!host.getAgentId().equals(agentId)) {
                                    throw new ResponseStatusException(
                                            HttpStatus.CONFLICT, "이미 등록된 Docker daemon");
                                }
                            });
        }
        if (existing.isPresent()) {
            var host = existing.get();
            if (identity != null
                    && host.getDaemonIdentity() != null
                    && !host.getDaemonIdentity().equals(identity)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "호스트 daemon 변경 확인 필요");
            }
            if (identity != null) host.attachDaemon(identity);
            return host.getId();
        }
        return topology.saveHostAndFlush(new ManagedHost(agentId, identity)).getId();
    }

    /** DB 연결 정보와 담당 Agent·갱신 시각을 바탕으로 관측 및 작업 대상 비교용 버전을 계산합니다. */
    public static String targetVersion(ManagedDatabase database) {
        String binding =
                database.getId()
                        + "|"
                        + database.getHost()
                        + "|"
                        + database.getPort()
                        + "|"
                        + database.getDatabaseName()
                        + "|"
                        + database.getAssignedAgentId()
                        + "|"
                        + database.getUpdatedAt();
        return UUID.nameUUIDFromBytes(binding.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** 인증된 담당 Agent에만 제공하는 DB 접속 정보와 관측 대상 버전입니다. */
    public record Target(
            Long databaseId,
            String host,
            int port,
            String databaseName,
            String username,
            String password,
            String targetVersion) {}

    /** 인증된 Agent에 할당된 활성 MySQL DB의 관측 대상과 접속 자격 증명을 반환합니다. */
    @Transactional(readOnly = true)
    public List<Target> targets(Long agentId, String token) {
        authenticate(agentId, token);
        return databases.findAll().stream()
                .filter(
                        database ->
                                Objects.equals(database.getAssignedAgentId(), agentId)
                                        && database.getStatus() == DatabaseStatus.ACTIVE
                                        && database.getEngine() == DatabaseEngine.MYSQL)
                .flatMap(
                        database ->
                                credentials.findByDatabaseId(database.getId()).stream()
                                        .map(
                                                credential ->
                                                        new Target(
                                                                database.getId(),
                                                                database.getHost(),
                                                                database.getPort(),
                                                                database.getDatabaseName(),
                                                                credential.getUsername(),
                                                                cipher.decrypt(
                                                                        credential
                                                                                .getEncryptedPassword()),
                                                                targetVersion(database))))
                .toList();
    }

    /** DB를 잠그고 담당 Agent·대상 버전·시각 순서를 검증한 뒤 관측을 저장합니다. 오래되거나 중복된 보고와 관리형 UUID 변경은 거절합니다. */
    public void observe(
            Long agentId,
            String token,
            Long databaseId,
            String version,
            String serverUuid,
            String status,
            Instant observedAt) {
        authenticate(agentId, token);
        var database = databases.findLockedById(databaseId).orElseThrow();
        if (!Objects.equals(database.getAssignedAgentId(), agentId)
                || database.getStatus() != DatabaseStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "관측 담당 Agent 불일치");
        }
        if (!targetVersion(database).equals(version)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 대상 변경");
        }
        validateObservationTime(databaseId, observedAt);
        if (!Set.of("UP", "DOWN").contains(status == null ? "" : status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "관측 상태 오류");
        }
        var host =
                topology.findHostByAgentId(agentId)
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.CONFLICT, "호스트 등록 필요"));
        String instanceId = database.getInstanceId();
        if ("UP".equals(status)) {
            instanceId = bindObservedInstance(database, serverUuid);
        }
        topology.saveObservation(
                new InstanceObservation(
                        databaseId, instanceId, host.getId(), version, status, observedAt));
    }

    private void validateObservationTime(Long databaseId, Instant observedAt) {
        if (observedAt == null
                || observedAt.isBefore(Instant.now().minusSeconds(OBSERVATION_MAX_AGE_SECONDS))
                || observedAt.isAfter(Instant.now().plusSeconds(OBSERVATION_CLOCK_SKEW_SECONDS))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 시각 만료");
        }
        var previous = topology.findObservationByDatabaseId(databaseId);
        if (previous.isPresent() && !observedAt.isAfter(previous.get().getObservedAt())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이전 관측 보고");
        }
    }

    private String bindObservedInstance(ManagedDatabase database, String serverUuid) {
        try {
            if (!UUID.fromString(serverUuid).toString().equalsIgnoreCase(serverUuid)) {
                throw new IllegalArgumentException();
            }
        } catch (Exception invalidUuid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "server UUID 오류");
        }
        if (database.getInstanceId() != null) {
            var managed = topology.findInstanceById(database.getInstanceId()).orElse(null);
            if (managed != null
                    && "FLEETOPS_MANAGED".equals(managed.getOwnership())
                    && !serverUuid.equals(managed.getServerUuid())) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "관리형 DB의 UUID가 변경되었습니다. 자원 확인이 필요합니다.");
            }
        }
        var instance =
                topology.findInstanceByServerUuid(serverUuid)
                        .orElseGet(
                                () ->
                                        topology.saveInstanceAndFlush(
                                                DatabaseInstance.external(serverUuid)));
        database.linkInstance(instance.getId());
        return instance.getId();
    }

    /** 복구 실행이 보고한 호스트·후보·볼륨·runtime 식별과 서버 UUID입니다. 상태 생략 시 running으로 처리합니다. */
    public record RecoveryResource(
            String hostId,
            String instanceId,
            String volumeId,
            String runtimeId,
            String serverUuid,
            String state) {
        public RecoveryResource(
                String hostId,
                String instanceId,
                String volumeId,
                String runtimeId,
                String serverUuid) {
            this(hostId, instanceId, volumeId, runtimeId, serverUuid, "running");
        }
    }

    /** 복구 자원 식별을 검증해 기록합니다. 같은 후보·실행 식별은 재사용하며, UUID 없는 실패 볼륨도 점검 대상으로 보존합니다. */
    public void recordRecovery(Long agentId, String candidateId, RecoveryResource resource) {
        var host = topology.findHostByAgentId(agentId).orElseThrow();
        if (!Objects.equals(candidateId, resource.instanceId())
                || !Objects.equals(candidateId, resource.volumeId())
                || !host.getId().equals(resource.hostId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "복구 자원 식별 불일치");
        }
        var volume =
                new ManagedVolume(
                        resource.volumeId(),
                        resource.hostId(),
                        candidateId,
                        "fleetops-volume-" + resource.volumeId());
        if (!"running".equals(resource.state())
                || resource.serverUuid() == null
                || resource.serverUuid().isBlank()) {
            volume.requireInspection();
        }
        topology.saveVolume(volume);
        if (resource.serverUuid() == null || resource.serverUuid().isBlank()) return;
        if (resource.runtimeId() == null || resource.runtimeId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "복구 runtime 식별 누락");
        }
        try {
            UUID.fromString(resource.serverUuid());
        } catch (Exception invalidUuid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "복구 UUID 오류");
        }
        var existing = topology.findInstanceById(candidateId);
        if (existing.isPresent()) {
            var instance = existing.get();
            if (!Objects.equals(instance.getHostId(), resource.hostId())
                    || !Objects.equals(instance.getRuntimeRef(), resource.runtimeId())
                    || !Objects.equals(instance.getServerUuid(), resource.serverUuid())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "복구 자원 변경");
            }
            return;
        }
        topology.saveInstanceAndFlush(
                DatabaseInstance.recovery(
                        candidateId,
                        resource.hostId(),
                        resource.runtimeId(),
                        resource.serverUuid()));
    }

    /** 등록된 인스턴스 신원과 마지막 관측을 결합한 조회 결과입니다. 유효 관측이 없으면 상태는 UNKNOWN입니다. */
    public record View(
            String instanceId,
            String hostId,
            String observerHostId,
            String ownership,
            String serverUuid,
            String status,
            Instant observedAt) {}

    /** 현재 연결 버전에 맞는 15초 이내 관측만 상태에 반영하며 저장된 자원 신원은 그대로 반환합니다. */
    @Transactional(readOnly = true)
    public View view(Long databaseId) {
        var database = databases.findById(databaseId).orElseThrow();
        var observation = topology.findObservationByDatabaseId(databaseId).orElse(null);
        var instance =
                database.getInstanceId() == null
                        ? null
                        : topology.findInstanceById(database.getInstanceId()).orElse(null);
        boolean fresh =
                observation != null
                        && observation.getTargetVersion().equals(targetVersion(database))
                        && observation
                                .getObservedAt()
                                .isAfter(Instant.now().minusSeconds(OBSERVATION_FRESHNESS_SECONDS));
        return new View(
                instance == null ? null : instance.getId(),
                instance == null ? null : instance.getHostId(),
                observation == null ? null : observation.getObserverHostId(),
                instance == null ? "EXTERNAL" : instance.getOwnership(),
                instance == null ? null : instance.getServerUuid(),
                fresh ? observation.getStatus() : "UNKNOWN",
                observation == null ? null : observation.getObservedAt());
    }
}
