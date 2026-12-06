package com.dbfleetops.recovery;
import com.dbfleetops.backup.domain.*;
import com.dbfleetops.backup.infra.*;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.task.application.required.TaskStore;
import com.dbfleetops.operation.task.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
class RecoveryBackupSourceTest {
 @Test void sameDatabaseIdCannotReuseBackupFromOldHostOrSchema() {
  var verifications=mock(BackupRestoreVerificationRepository.class);var tasks=mock(TaskStore.class);var databases=mock(ManagedDatabaseRepository.class);
  var current=mock(ManagedDatabase.class);when(current.getHost()).thenReturn("new-server");when(current.getPort()).thenReturn(3306);when(current.getDatabaseName()).thenReturn("new_schema");when(databases.findById(1L)).thenReturn(Optional.of(current));
  var verified=mock(BackupRestoreVerification.class);when(verified.getTechnicalStatus()).thenReturn(TechnicalVerificationStatus.VERIFIED);when(verified.getBackupTaskId()).thenReturn(2L);
  when(verifications.findByDatabaseIdAndStatusOrderByCreatedAtDesc(1L,BackupRestoreVerificationStatus.VERIFIED)).thenReturn(List.of(verified));
  for(String original:List.of("{\"host\":\"old-server\",\"port\":3306,\"databaseName\":\"new_schema\"}","{\"host\":\"new-server\",\"port\":3306,\"databaseName\":\"old_schema\"}")) {
   var task=OperationTask.create(3L,OperationTaskType.MYSQL_LOGICAL_BACKUP,original);when(tasks.findById(2L)).thenReturn(Optional.of(task));
   var source=new RecoveryBackupSource(verifications,mock(BackupRestoreVerificationItemRepository.class),tasks,new ObjectMapper(),databases,mock(RecoveryRules.class));
   assertThatThrownBy(()->source.latest(1L,3L)).hasMessageContaining("복구 가능 백업 없음");
  }
 }
}
