package com.dbfleetops.recovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.backup.domain.*;
import com.dbfleetops.backup.infra.*;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.*;

class RecoveryBackupSourceTest {
    @Test
    void selectsStoredArtifactWithoutLegacyBackupLookup() {
        var artifacts = mock(com.dbfleetops.backup.application.BackupArtifactService.class);
        var json = new ObjectMapper();
        var backup =
                json.createObjectNode().put("artifactId", 9).put("collectedArchiveId", "archive-9");
        backup.putArray("rules");
        when(artifacts.recoveryBackup(1L, 3L)).thenReturn(backup);
        var source =
                new RecoveryBackupSource(
                        mock(BackupRestoreVerificationRepository.class),
                        mock(BackupRestoreVerificationItemRepository.class),
                        mock(TaskStore.class),
                        json,
                        mock(ManagedDatabaseRepository.class),
                        mock(RecoveryRules.class),
                        artifacts);
        assertThat(source.latest(1L, 3L).path("artifactId").asLong()).isEqualTo(9);
    }

    @Test
    void sameDatabaseIdCannotReuseBackupFromOldHostOrSchema() {
        var verifications = mock(BackupRestoreVerificationRepository.class);
        var tasks = mock(TaskStore.class);
        var databases = mock(ManagedDatabaseRepository.class);
        var current = mock(ManagedDatabase.class);
        when(current.getHost()).thenReturn("new-server");
        when(current.getPort()).thenReturn(3306);
        when(current.getDatabaseName()).thenReturn("new_schema");
        when(databases.findById(1L)).thenReturn(Optional.of(current));
        var verified = mock(BackupRestoreVerification.class);
        when(verified.getTechnicalStatus()).thenReturn(TechnicalVerificationStatus.VERIFIED);
        when(verified.getBackupTaskId()).thenReturn(2L);
        when(verifications.findByDatabaseIdAndStatusOrderByCreatedAtDesc(
                        1L, BackupRestoreVerificationStatus.VERIFIED))
                .thenReturn(List.of(verified));
        for (String original :
                List.of(
                        "{\"host\":\"old-server\",\"port\":3306,\"databaseName\":\"new_schema\"}",
                        "{\"host\":\"new-server\",\"port\":3306,\"databaseName\":\"old_schema\"}")) {
            var task = OperationTask.create(3L, OperationTaskType.MYSQL_LOGICAL_BACKUP, original);
            when(tasks.findById(2L)).thenReturn(Optional.of(task));
            var source =
                    new RecoveryBackupSource(
                            verifications,
                            mock(BackupRestoreVerificationItemRepository.class),
                            tasks,
                            new ObjectMapper(),
                            databases,
                            mock(RecoveryRules.class),
                            mock(com.dbfleetops.backup.application.BackupArtifactService.class));
            assertThatThrownBy(() -> source.latest(1L, 3L)).hasMessageContaining("복구 가능 백업 없음");
        }
    }

    @Test
    void manualBackupKeepsObservedServerVersion() {
        var v = mock(BackupRestoreVerificationRepository.class);
        var items = mock(BackupRestoreVerificationItemRepository.class);
        var tasks = mock(TaskStore.class);
        var dbs = mock(ManagedDatabaseRepository.class);
        var db = mock(ManagedDatabase.class);
        when(db.getHost()).thenReturn("source");
        when(db.getPort()).thenReturn(3306);
        when(db.getDatabaseName()).thenReturn("orders");
        when(dbs.findById(1L)).thenReturn(Optional.of(db));
        var verified = mock(BackupRestoreVerification.class);
        when(verified.getTechnicalStatus()).thenReturn(TechnicalVerificationStatus.VERIFIED);
        when(verified.getBackupTaskId()).thenReturn(2L);
        when(verified.getRestoreVerifyTaskId()).thenReturn(4L);
        when(verified.getId()).thenReturn(5L);
        when(v.findByDatabaseIdAndStatusOrderByCreatedAtDesc(
                        1L, BackupRestoreVerificationStatus.VERIFIED))
                .thenReturn(List.of(verified));
        var task = mock(OperationTask.class);
        when(task.getAgentId()).thenReturn(3L);
        when(task.getParametersJson())
                .thenReturn("{\"host\":\"source\",\"port\":3306,\"databaseName\":\"orders\"}");
        when(task.getResultPayloadJson())
                .thenReturn(
                        "{\"sourceServerUuid\":\"uuid\",\"serverVersion\":\"8.4.13\",\"binlogPosition\":{\"file\":\"bin.000001\",\"position\":100}}");
        when(tasks.findById(2L)).thenReturn(Optional.of(task));
        var validation = mock(OperationTask.class);
        when(validation.getParametersJson()).thenReturn("{\"businessRules\":[]}");
        when(tasks.findById(4L)).thenReturn(Optional.of(validation));
        var item = mock(BackupRestoreVerificationItem.class);
        when(item.getRowCount()).thenReturn(1L);
        when(item.getTableName()).thenReturn("stock");
        when(items.findByVerificationIdOrderByTableNameAsc(5L)).thenReturn(List.of(item));
        var source =
                new RecoveryBackupSource(
                        v,
                        items,
                        tasks,
                        new ObjectMapper(),
                        dbs,
                        mock(RecoveryRules.class),
                        mock(com.dbfleetops.backup.application.BackupArtifactService.class));
        assertThat(source.latest(1L, 3L).path("serverVersion").asText()).isEqualTo("8.4.13");
        when(task.getParametersJson())
                .thenReturn(
                        "{\"host\":\"source\",\"port\":3306,\"databaseName\":\"orders\",\"protection\":true}");
        assertThatThrownBy(() -> source.latest(1L, 3L)).hasMessageContaining("복구 가능 백업 없음");
    }
}
