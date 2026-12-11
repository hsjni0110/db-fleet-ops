package com.dbfleetops.operation.workflow.recovery;

import com.dbfleetops.operation.task.domain.OperationTaskType;

import java.util.Arrays;

/** 복구 프로토콜의 동작 이름을 해당 Agent Task 종류에 명시적으로 연결합니다. */
enum RecoveryAction {
    CATALOG("catalog", OperationTaskType.MYSQL_RECOVERY_CATALOG),
    PLAN("plan", OperationTaskType.MYSQL_RECOVERY_PLAN),
    RESTORE("restore", OperationTaskType.MYSQL_RECOVERY_RESTORE),
    REPLAY("replay", OperationTaskType.MYSQL_RECOVERY_REPLAY),
    VERIFY("verify", OperationTaskType.MYSQL_RECOVERY_VERIFY);

    private final String wireName;
    private final OperationTaskType taskType;

    RecoveryAction(String wireName, OperationTaskType taskType) {
        this.wireName = wireName;
        this.taskType = taskType;
    }

    String wireName() {
        return wireName;
    }

    OperationTaskType taskType() {
        return taskType;
    }

    static RecoveryAction fromWireName(String wireName) {
        return Arrays.stream(values())
                .filter(action -> action.wireName.equals(wireName))
                .findFirst()
                .orElseThrow(
                        () -> new IllegalArgumentException("Unknown recovery action: " + wireName));
    }

    static RecoveryAction fromTaskType(OperationTaskType taskType) {
        return Arrays.stream(values())
                .filter(action -> action.taskType == taskType)
                .findFirst()
                .orElseThrow(
                        () -> new IllegalArgumentException("Not a recovery task: " + taskType));
    }
}
