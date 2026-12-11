package com.dbfleetops.operation.workflow.recovery;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.operation.task.domain.OperationTaskType;

import org.junit.jupiter.api.Test;

class RecoveryActionTest {
    @Test
    void mapsEveryProtocolActionToItsExplicitTask() {
        assertThat(RecoveryAction.fromWireName("catalog").taskType())
                .isEqualTo(OperationTaskType.MYSQL_RECOVERY_CATALOG);
        assertThat(RecoveryAction.fromWireName("plan").taskType())
                .isEqualTo(OperationTaskType.MYSQL_RECOVERY_PLAN);
        assertThat(RecoveryAction.fromWireName("restore").taskType())
                .isEqualTo(OperationTaskType.MYSQL_RECOVERY_RESTORE);
        assertThat(RecoveryAction.fromWireName("replay").taskType())
                .isEqualTo(OperationTaskType.MYSQL_RECOVERY_REPLAY);
        assertThat(RecoveryAction.fromWireName("verify").taskType())
                .isEqualTo(OperationTaskType.MYSQL_RECOVERY_VERIFY);
        for (var action : RecoveryAction.values()) {
            assertThat(RecoveryAction.fromTaskType(action.taskType()).wireName())
                    .isEqualTo(action.wireName());
        }
        assertThatThrownBy(() -> RecoveryAction.fromWireName("invalid"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
