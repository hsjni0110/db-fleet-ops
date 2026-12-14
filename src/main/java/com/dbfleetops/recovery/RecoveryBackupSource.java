package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import com.dbfleetops.backup.domain.BackupRestoreVerificationStatus;
import com.dbfleetops.backup.domain.TechnicalVerificationStatus;
import com.dbfleetops.backup.infra.BackupRestoreVerificationItemRepository;
import com.dbfleetops.backup.infra.BackupRestoreVerificationRepository;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

@Component
public class RecoveryBackupSource {
    private final BackupRestoreVerificationRepository verifications;
    private final BackupRestoreVerificationItemRepository items;
    private final TaskStore tasks;
    private final ObjectMapper json;
    private final RecoveryRules rules;
    private final com.dbfleetops.backup.application.BackupArtifactService artifacts;
    private final com.dbfleetops.database.infra.ManagedDatabaseRepository databases;

    public RecoveryBackupSource(
            BackupRestoreVerificationRepository verifications,
            BackupRestoreVerificationItemRepository items,
            TaskStore tasks,
            ObjectMapper json,
            com.dbfleetops.database.infra.ManagedDatabaseRepository databases,
            RecoveryRules rules, com.dbfleetops.backup.application.BackupArtifactService artifacts) {
        this.artifacts=artifacts;
        this.verifications = verifications;
        this.items = items;
        this.tasks = tasks;
        this.json = json;
        this.databases = databases;
        this.rules = rules;
    }

    void pin(com.fasterxml.jackson.databind.JsonNode backup,String owner) {
        if(backup.path("artifactId").asLong()>0) artifacts.pin(backup.path("artifactId").asLong(),owner);
    }
    void release(com.fasterxml.jackson.databind.JsonNode backup,String owner) {
        if(backup.path("artifactId").asLong()>0) artifacts.release(backup.path("artifactId").asLong(),owner);
    }
    /** 저장된 사용자 정의 검증 규칙을 DB의 현재 규칙과 비교합니다. */
    public boolean rulesMatch(Long databaseId, com.fasterxml.jackson.databind.JsonNode saved) {
        return rules.matches(databaseId, saved);
    }

    /** 배정된 Agent의 사용 가능한 최신 검증 백업으로 복구용 백업 정보를 구성합니다. 사용할 수 없는 백업은 거부합니다. */
    public ObjectNode latest(Long databaseId,Long agentId) {return select(databaseId,agentId,null);}
    public ObjectNode forTime(Long databaseId,Long agentId,String at) {return select(databaseId,agentId,java.time.Instant.parse(at));}
    private ObjectNode select(Long databaseId,Long agentId,java.time.Instant at) {
        var stored=at==null?artifacts.recoveryBackup(databaseId,agentId):artifacts.recoveryBackup(databaseId,agentId,at);
        if(stored!=null) {
            var combined=stored.withArray("rules");
            for(var rule:rules.snapshot(databaseId)) combined.add(json.valueToTree(rule));
            return stored;
        }
        var current = databases.findById(databaseId).orElseThrow();
        for (var verified :
                verifications.findByDatabaseIdAndStatusOrderByCreatedAtDesc(
                        databaseId, BackupRestoreVerificationStatus.VERIFIED)) {
            if (verified.getTechnicalStatus() != TechnicalVerificationStatus.VERIFIED) continue;
            var task = tasks.findById(verified.getBackupTaskId()).orElseThrow();
            if (!task.getAgentId().equals(agentId)) continue;
            try {
                var original = json.readTree(task.getParametersJson());
                if(original.path("protection").asBoolean()) continue;
                if (!original.path("host").asText().equals(current.getHost())
                        || original.path("port").asInt() != current.getPort()
                        || !original.path("databaseName")
                                .asText()
                                .equals(current.getDatabaseName())) continue;
                var result = json.readTree(task.getResultPayloadJson());
                if (result.path("sourceServerUuid").asText().isBlank()) continue;
                if (!result.path("binlogPosition").hasNonNull("file")) continue;
                var backup =
                        json.createObjectNode()
                                .put("jobId", verified.getOperationJobId())
                                .put("taskId", verified.getBackupTaskId())
                                .put("file", verified.getBackupFile())
                                .put("sourceServerUuid", result.path("sourceServerUuid").asText())
                                .put("checksum", result.path("checksumSha256").asText())
                                .put("createdAt", result.path("createdAt").asText());
                if(result.hasNonNull("serverVersion")) backup.put("serverVersion",result.path("serverVersion").asText());
                backup.set("position", result.path("binlogPosition"));
                var validationTask =
                        tasks.findById(verified.getRestoreVerifyTaskId()).orElseThrow();
                var combined = backup.putArray("rules");
                for (var rule :
                        json.readTree(validationTask.getParametersJson()).path("businessRules"))
                    combined.add(rule);
                for (var rule : rules.snapshot(databaseId)) combined.add(json.valueToTree(rule));
                var tables = backup.putObject("tables");
                for (var item : items.findByVerificationIdOrderByTableNameAsc(verified.getId())) {
                    state(item.getRowCount() != null, "백업 테이블 행 수 검증 필요");
                    tables.put(item.getTableName(), item.getRowCount());
                }
                state(!tables.isEmpty(), "백업 테이블 검증 결과 없음");
                return backup;
            } catch (java.io.IOException e) {
                throw new IllegalStateException("백업 결과 JSON 오류", e);
            }
        }
        throw new IllegalStateException("복구 가능 백업 없음 · binlog 좌표를 포함한 백업 검증 필요");
    }
}
