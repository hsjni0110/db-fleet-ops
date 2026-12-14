package com.dbfleetops.backup.application;

import com.dbfleetops.agent.domain.Agent;
import com.dbfleetops.agent.domain.AgentStatus;
import com.dbfleetops.backup.domain.ArtifactReference;
import com.dbfleetops.backup.domain.BackupArtifact;
import com.dbfleetops.backup.domain.BackupPolicy;
import com.dbfleetops.backup.domain.BinlogSegment;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.DatabaseCredential;
import com.dbfleetops.database.domain.DatabaseStatus;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.topology.domain.ManagedHost;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Service
@Transactional
public class BackupArtifactService {
    private static final int ARTIFACT_PAGE_SIZE = 100;
    private static final Duration OBSERVATION_FRESHNESS = Duration.ofSeconds(60);
    private static final long BINLOG_HEADER_SIZE = 4;
    private static final Set<String> COLLECTION_BLOCKED_STATES =
            Set.of("DELETING", "DELETED", "UNKNOWN");

    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;
    private final CredentialCipher credentialCipher;

    public BackupArtifactService(
            EntityManager entityManager,
            ObjectMapper objectMapper,
            CredentialCipher credentialCipher) {
        this.entityManager = entityManager;
        this.objectMapper = objectMapper;
        this.credentialCipher = credentialCipher;
    }

    private JsonNode read(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (Exception e) {
            throw conflict("백업 근거 JSON 오류");
        }
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private BackupArtifact locked(Long artifactId) {
        BackupArtifact artifact =
                entityManager.find(
                        BackupArtifact.class, artifactId, LockModeType.PESSIMISTIC_WRITE);
        if (artifact == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "백업 산출물이 없습니다.");
        }
        return artifact;
    }

    public void recordVerified(
            Long backupTaskId, Long verificationTaskId, String verificationJson) {
        if (entityManager.find(BackupArtifact.class, backupTaskId) != null) {
            return;
        }
        OperationTask backupTask = entityManager.find(OperationTask.class, backupTaskId);
        OperationTask verificationTask =
                entityManager.find(OperationTask.class, verificationTaskId);
        if (backupTask == null || verificationTask == null) {
            throw conflict("백업 Task 근거가 없습니다.");
        }
        JsonNode input = read(backupTask.getParametersJson());
        JsonNode result = read(backupTask.getResultPayloadJson());
        JsonNode verification = read(verificationJson);
        Optional<ManagedHost> host =
                entityManager
                        .createQuery(
                                "select h from ManagedHost h where h.agentId=:agent",
                                ManagedHost.class)
                        .setParameter("agent", backupTask.getAgentId())
                        .getResultStream()
                        .findFirst();
        ObjectNode backup = recoveryInput(backupTask, verificationTask, result, verification);
        boolean sourceVerified =
                hasVerifiedSource(input, result)
                        && hasIsolatedVerification(verificationTask, verification)
                        && !backup.path("tables").isEmpty()
                        && result.path("binlogPosition").path("position").asLong()
                                >= BINLOG_HEADER_SIZE
                        && host.isPresent()
                        && backupTask.getExpectedInstanceId() != null;
        Instant createdAt;
        try {
            createdAt = Instant.parse(result.path("createdAt").asText());
        } catch (Exception invalid) {
            createdAt = Instant.now();
            sourceVerified = false;
        }
        entityManager.persist(
                new BackupArtifact(
                        backupTaskId,
                        input.path("databaseId").asLong(),
                        backupTask.getAgentId(),
                        host.map(ManagedHost::getId).orElse(null),
                        backupTask.getExpectedInstanceId(),
                        result.path("backupFile").asText(),
                        result.path("checksumSha256").asText(),
                        result.path("sourceServerUuid").asText(),
                        result.path("serverVersion").asText(),
                        sourceVerified,
                        backup.toString(),
                        createdAt));
    }

    private ObjectNode recoveryInput(
            OperationTask backupTask,
            OperationTask verificationTask,
            JsonNode result,
            JsonNode verification) {
        ObjectNode backup =
                objectMapper
                        .createObjectNode()
                        .put("artifactId", backupTask.getId())
                        .put("jobId", backupTask.getOperationJobId())
                        .put("taskId", backupTask.getId())
                        .put("file", result.path("backupFile").asText())
                        .put("checksum", result.path("checksumSha256").asText())
                        .put("createdAt", result.path("createdAt").asText())
                        .put("sourceServerUuid", result.path("sourceServerUuid").asText())
                        .put("serverVersion", result.path("serverVersion").asText());
        backup.set("position", result.path("binlogPosition"));
        ObjectNode tables = backup.putObject("tables");
        for (JsonNode item : verification.path("items")) {
            if (item.hasNonNull("rowCount")) {
                tables.put(item.path("tableName").asText(), item.path("rowCount").asLong());
            }
        }
        JsonNode rules = read(verificationTask.getParametersJson()).path("businessRules");
        backup.set("rules", rules.isArray() ? rules : objectMapper.createArrayNode());
        return backup;
    }

    private boolean hasVerifiedSource(JsonNode input, JsonNode result) {
        return result.path("sourceBound").asBoolean()
                && "SCHEMA".equals(result.path("scope").asText())
                && input.path("expectedServerUuid")
                        .asText()
                        .equals(result.path("sourceServerUuid").asText());
    }

    private boolean hasIsolatedVerification(OperationTask verificationTask, JsonNode verification) {
        return read(verificationTask.getParametersJson()).path("isolated").asBoolean()
                && "REMOVED".equals(verification.path("resource").path("state").asText());
    }

    public record ArtifactView(
            Long id,
            Long databaseId,
            String sourceInstanceId,
            String sourceUuid,
            String hostId,
            String scope,
            String version,
            String state,
            String archiveId,
            String confirmedAt,
            String receivedFile,
            long receivedPosition,
            String confirmedFile,
            long confirmedPosition,
            Instant checkedAt,
            boolean pinned,
            boolean deletionCandidate,
            String reason,
            List<String> referenceOwners,
            Long retireJobId,
            Instant createdAt) {}

    @Transactional(readOnly = true)
    public List<ArtifactView> list(Long databaseId) {
        return list(databaseId, 0);
    }

    @Transactional(readOnly = true)
    public List<ArtifactView> list(Long databaseId, int offset) {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "조회 위치는 0 이상이어야 합니다.");
        }
        BackupPolicy policy = entityManager.find(BackupPolicy.class, databaseId);
        return entityManager
                .createQuery(
                        """
                        select artifact from BackupArtifact artifact
                        where artifact.databaseId = :databaseId
                        order by artifact.createdAt desc, artifact.id desc
                        """,
                        BackupArtifact.class)
                .setParameter("databaseId", databaseId)
                .setFirstResult(offset)
                .setMaxResults(ARTIFACT_PAGE_SIZE)
                .getResultList()
                .stream()
                .map(artifact -> artifactView(artifact, policy))
                .toList();
    }

    private ArtifactView artifactView(BackupArtifact artifact, BackupPolicy policy) {
        boolean pinned = hasReferences(artifact.getId());
        boolean expired =
                policy != null && policy.isExpired(artifact.getCreatedAt(), Instant.now());
        boolean deletionCandidate =
                expired && !pinned && !COLLECTION_BLOCKED_STATES.contains(artifact.getState());
        return new ArtifactView(
                artifact.getId(),
                artifact.getDatabaseId(),
                artifact.getSourceInstanceId(),
                artifact.getSourceUuid(),
                artifact.getHostId(),
                artifact.getScope(),
                artifact.getServerVersion(),
                observedState(artifact),
                artifact.getArchiveId(),
                artifact.getConfirmedAt(),
                artifact.getReceivedFile(),
                artifact.getReceivedPosition(),
                artifact.getConfirmedFile(),
                artifact.getConfirmedPosition(),
                artifact.getCheckedAt(),
                pinned,
                deletionCandidate,
                artifact.getReason(),
                referenceOwners(artifact.getId()),
                artifact.getRetireJobId(),
                artifact.getCreatedAt());
    }

    private String observedState(BackupArtifact artifact) {
        if ("AVAILABLE".equals(artifact.getState())
                && (artifact.getCheckedAt() == null
                        || artifact.getCheckedAt()
                                .isBefore(Instant.now().minus(OBSERVATION_FRESHNESS)))) {
            return "UNKNOWN";
        }
        return artifact.getState();
    }

    private List<String> referenceOwners(Long artifactId) {
        return entityManager
                .createQuery(
                        "select reference.owner from ArtifactReference reference where"
                                + " reference.artifactId = :id",
                        String.class)
                .setParameter("id", artifactId)
                .getResultList();
    }

    private void authenticate(Long agentId, String token) {
        var agent = entityManager.find(Agent.class, agentId);
        if (token == null
                || agent == null
                || agent.getStatus() == AgentStatus.DISABLED
                || !agent.matchesToken(token))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent 인증 실패");
    }

    public List<ObjectNode> targets(Long agentId, String token) {
        authenticate(agentId, token);
        List<ObjectNode> targets = new ArrayList<>();
        Set<Long> newestDatabases = new HashSet<>();
        Set<Long> availableDatabases = new HashSet<>();
        for (BackupArtifact artifact : collectionCandidates(agentId)) {
            ManagedDatabase database =
                    entityManager.find(ManagedDatabase.class, artifact.getDatabaseId());
            BackupPolicy policy = entityManager.find(BackupPolicy.class, artifact.getDatabaseId());
            if (!canCollect(artifact, database, policy, agentId)) {
                continue;
            }
            // 새 기준점이 확정되면 이전 아카이브는 고정해 반복 수집·저장 증가를 제한한다.
            boolean newest = newestDatabases.add(artifact.getDatabaseId());
            boolean available =
                    "AVAILABLE".equals(artifact.getState())
                            && availableDatabases.add(artifact.getDatabaseId());
            if (newest || available) {
                targets.add(collectionTarget(database, artifact));
            }
        }
        return targets;
    }

    private List<BackupArtifact> collectionCandidates(Long agentId) {
        return entityManager
                .createQuery(
                        """
                        select artifact from BackupArtifact artifact
                        where artifact.agentId = :agent
                          and artifact.state in ('VALIDATED', 'AVAILABLE', 'INVALID')
                          and (
                            not exists (
                                select newer.id from BackupArtifact newer
                                where newer.databaseId = artifact.databaseId
                                  and newer.agentId = artifact.agentId
                                  and newer.state in ('VALIDATED', 'AVAILABLE', 'INVALID')
                                  and (newer.createdAt > artifact.createdAt
                                    or (newer.createdAt = artifact.createdAt and newer.id > artifact.id))
                            )
                            or (artifact.state = 'AVAILABLE' and not exists (
                                select usable.id from BackupArtifact usable
                                where usable.databaseId = artifact.databaseId
                                  and usable.agentId = artifact.agentId
                                  and usable.state = 'AVAILABLE'
                                  and (usable.createdAt > artifact.createdAt
                                    or (usable.createdAt = artifact.createdAt and usable.id > artifact.id))
                            ))
                          )
                        order by artifact.createdAt desc, artifact.id desc
                        """,
                        BackupArtifact.class)
                .setParameter("agent", agentId)
                .getResultList();
    }

    private boolean canCollect(
            BackupArtifact artifact, ManagedDatabase database, BackupPolicy policy, Long agentId) {
        return policy != null
                && policy.isEnabled()
                && database != null
                && database.getStatus() == DatabaseStatus.ACTIVE
                && Objects.equals(database.getAssignedAgentId(), agentId)
                && Objects.equals(database.getInstanceId(), artifact.getSourceInstanceId());
    }

    private ObjectNode collectionTarget(ManagedDatabase database, BackupArtifact artifact) {
        DatabaseCredential credential =
                entityManager
                        .createQuery(
                                "select credential from DatabaseCredential credential where"
                                        + " credential.databaseId = :databaseId",
                                DatabaseCredential.class)
                        .setParameter("databaseId", database.getId())
                        .getSingleResult();
        ObjectNode target =
                objectMapper
                        .createObjectNode()
                        .put("databaseId", database.getId())
                        .put("databaseName", database.getName())
                        .put("schema", database.getDatabaseName())
                        .put("host", database.getHost())
                        .put("port", database.getPort())
                        .put("username", credential.getUsername())
                        .put(
                                "password",
                                credentialCipher.decrypt(credential.getEncryptedPassword()));
        target.set("backup", read(artifact.getBackupJson()));
        return target;
    }

    public void report(Long agentId, String token, Long artifactId, JsonNode report) {
        authenticate(agentId, token);
        BackupArtifact artifact = locked(artifactId);
        requireCollectionAllowed(artifact, agentId);
        if (report.hasNonNull("error")) {
            artifact.invalid("수집 실패 · 원본·저장소·로그 공백 확인 필요", Instant.now());
            return;
        }
        validateReportIdentity(artifact, report);
        validateBoundary(artifact, report);
        for (JsonNode log : report.path("logs")) {
            recordSegment(artifact.getId(), report, log);
        }
        artifact.collected(
                report.path("archiveId").asText(),
                report.path("confirmedAt").asText(),
                report.path("received").path("file").asText(),
                report.path("received").path("position").asLong(),
                report.path("confirmed").path("file").asText(),
                report.path("confirmed").path("position").asLong(),
                Instant.now());
        if (report.hasNonNull("warning")) {
            artifact.warning("신규 수집 중단 · 이전 확정 구간만 사용 가능");
        }
    }

    private void requireCollectionAllowed(BackupArtifact artifact, Long agentId) {
        if (!Objects.equals(artifact.getAgentId(), agentId)
                || COLLECTION_BLOCKED_STATES.contains(artifact.getState())) {
            throw conflict("수집 대상 또는 상태 변경");
        }
    }

    private void validateReportIdentity(BackupArtifact artifact, JsonNode report) {
        if (!report.path("archiveId").asText().matches("archive-[0-9]+")
                || !Objects.equals(report.path("serverUuid").asText(), artifact.getSourceUuid())
                || !report.path("logs").isArray()
                || report.path("logs").isEmpty()) {
            throw conflict("수집 근거 식별 불일치");
        }
    }

    private void recordSegment(Long artifactId, JsonNode report, JsonNode log) {
        String file = log.path("name").asText();
        String checksum = log.path("checksum").asText();
        long start = log.path("start").asLong();
        long end = log.path("end").asLong();
        if (!file.matches("[A-Za-z0-9_-]+\\.[0-9]+")
                || !checksum.matches("[a-f0-9]{64}")
                || start < BINLOG_HEADER_SIZE
                || end < start) {
            throw conflict("수집 구간 형식 오류");
        }
        BinlogSegment segment =
                new BinlogSegment(
                        artifactId,
                        report.path("archiveId").asText(),
                        report.path("serverUuid").asText(),
                        file,
                        start,
                        end,
                        checksum);
        BinlogSegment existing = entityManager.find(BinlogSegment.class, segment.getId());
        if (existing == null) {
            entityManager.persist(segment);
        } else if (!existing.getChecksum().equals(checksum)
                || existing.getStartPosition() != start
                || existing.getEndPosition() != end) {
            throw conflict("불변 구간 변경 거부");
        }
    }

    private void validateBoundary(BackupArtifact artifact, JsonNode report) {
        JsonNode base = read(artifact.getBackupJson()).path("position");
        try {
            validateReportedEndpoints(base, report);
            validateForwardProgress(artifact, report);
            Instant.parse(report.path("confirmedAt").asText());
            validateLogContinuity(report.path("logs"));
        } catch (ResponseStatusException conflict) {
            throw conflict;
        } catch (Exception invalid) {
            throw conflict("확정 범위 형식 오류");
        }
    }

    private void validateReportedEndpoints(JsonNode base, JsonNode report) {
        JsonNode logs = report.path("logs");
        JsonNode first = logs.get(0);
        JsonNode last = logs.get(logs.size() - 1);
        JsonNode confirmed = report.path("confirmed");
        JsonNode received = report.path("received");
        boolean startsAtBackup =
                first.path("name").asText().equals(base.path("file").asText())
                        && first.path("start").asLong() == base.path("position").asLong();
        boolean endsAtConfirmed =
                last.path("name").asText().equals(confirmed.path("file").asText())
                        && last.path("end").asLong() == confirmed.path("position").asLong();
        if (!startsAtBackup
                || !endsAtConfirmed
                || comparePosition(
                                received.path("file").asText(),
                                received.path("position").asLong(),
                                confirmed.path("file").asText(),
                                confirmed.path("position").asLong())
                        < 0) {
            throw conflict("수신·확정 범위 근거 불일치");
        }
    }

    private void validateForwardProgress(BackupArtifact artifact, JsonNode report) {
        if (artifact.getConfirmedFile() == null) {
            return;
        }
        JsonNode confirmed = report.path("confirmed");
        if (comparePosition(
                                confirmed.path("file").asText(),
                                confirmed.path("position").asLong(),
                                artifact.getConfirmedFile(),
                                artifact.getConfirmedPosition())
                        < 0
                || Instant.parse(report.path("confirmedAt").asText())
                        .isBefore(Instant.parse(artifact.getConfirmedAt()))) {
            throw conflict("이전 확정 범위로 되돌릴 수 없습니다.");
        }
    }

    private void validateLogContinuity(JsonNode logs) {
        for (int index = 1; index < logs.size(); index++) {
            String previous = logs.get(index - 1).path("name").asText();
            String next = logs.get(index).path("name").asText();
            int suffixOffset = previous.lastIndexOf('.');
            if (suffixOffset < 0
                    || !next.startsWith(previous.substring(0, suffixOffset + 1))
                    || Long.parseLong(next.substring(suffixOffset + 1))
                            != Long.parseLong(previous.substring(suffixOffset + 1)) + 1
                    || logs.get(index).path("start").asLong() != BINLOG_HEADER_SIZE) {
                throw conflict("확정 파일 연결 공백");
            }
        }
    }

    private int comparePosition(
            String file, long position, String previous, long previousPosition) {
        if (position < BINLOG_HEADER_SIZE
                || previousPosition < BINLOG_HEADER_SIZE
                || !file.matches("[A-Za-z0-9_-]+\\.[0-9]+")
                || !previous.matches("[A-Za-z0-9_-]+\\.[0-9]+")) {
            throw conflict("확정 좌표 형식 오류");
        }
        int dot = file.lastIndexOf('.');
        if (!previous.startsWith(file.substring(0, dot + 1))) {
            throw conflict("확정 파일 출처 변경");
        }
        int order =
                Long.compare(
                        Long.parseLong(file.substring(dot + 1)),
                        Long.parseLong(previous.substring(dot + 1)));
        return order == 0 ? Long.compare(position, previousPosition) : order;
    }

    public boolean hasReferences(Long id) {
        return entityManager
                        .createQuery(
                                "select count(r) from ArtifactReference r where r.artifactId=:id",
                                Long.class)
                        .setParameter("id", id)
                        .getSingleResult()
                > 0;
    }

    public void pin(Long artifactId, String owner) {
        BackupArtifact artifact = locked(artifactId);
        if (!"AVAILABLE".equals(artifact.getState())) {
            throw conflict("사용 가능한 확정 산출물이 아닙니다.");
        }
        ArtifactReference reference = new ArtifactReference(artifactId, owner);
        if (entityManager.find(ArtifactReference.class, reference.getId()) == null) {
            entityManager.persist(reference);
        }
    }

    public void release(Long artifactId, String owner) {
        locked(artifactId);
        ArtifactReference reference =
                entityManager.find(ArtifactReference.class, artifactId + ":" + owner);
        if (reference != null) {
            entityManager.remove(reference);
        }
    }

    public ObjectNode recoveryBackup(Long databaseId, Long agentId, Instant at) {
        try (var candidates =
                entityManager
                        .createQuery(
                                "select a from BackupArtifact a where a.databaseId=:db and"
                                        + " a.agentId=:agent and a.state='AVAILABLE' and"
                                        + " a.createdAt<=:at order by a.createdAt desc",
                                BackupArtifact.class)
                        .setParameter("db", databaseId)
                        .setParameter("agent", agentId)
                        .setParameter("at", at)
                        .getResultStream()) {
            return candidates
                    .filter(a -> !Instant.parse(a.getConfirmedAt()).isBefore(at))
                    .findFirst()
                    .map(this::backupView)
                    .orElse(null);
        }
    }

    public ObjectNode recoveryBackup(Long databaseId, Long agentId) {
        var candidates =
                entityManager
                        .createQuery(
                                "select a from BackupArtifact a where a.databaseId=:db and"
                                        + " a.agentId=:agent and a.state='AVAILABLE' order by"
                                        + " a.createdAt desc",
                                BackupArtifact.class)
                        .setParameter("db", databaseId)
                        .setParameter("agent", agentId)
                        .setMaxResults(1)
                        .getResultList();
        if (candidates.isEmpty()) {
            return null;
        }
        return backupView(candidates.getFirst());
    }

    private ObjectNode backupView(BackupArtifact artifact) {
        var backup = (ObjectNode) read(artifact.getBackupJson());
        backup.put("collectedArchiveId", artifact.getArchiveId());
        return backup;
    }
}
