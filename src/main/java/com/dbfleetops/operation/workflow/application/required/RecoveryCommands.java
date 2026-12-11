package com.dbfleetops.operation.workflow.application.required;

public interface RecoveryCommands {
    /** Agent가 실행할 복구 명령입니다. 입력 JSON은 기존 Agent 프로토콜 형식을 그대로 사용합니다. */
    record Command(Long agentId, String action, String parametersJson) {}

    /** 다음 명령이 있으면 같은 Job을 이어서 실행합니다. 없으면 passed와 summary로 최종 결과를 결정합니다. */
    record Outcome(Command next, boolean passed, String summary) {}

    /** 첫 대기 작업을 확인하고 Agent에 배정하기 전에 변경된 DB 연결 정보를 거부합니다. */
    Command start(Long jobId);

    /** 성공으로 보고된 Task의 JSON 결과를 반영하고 다음 단계 또는 종료를 결정합니다. JSON에는 복구 오류가 담길 수도 있습니다. */
    Outcome complete(Long jobId, String action, String resultJson);
}
