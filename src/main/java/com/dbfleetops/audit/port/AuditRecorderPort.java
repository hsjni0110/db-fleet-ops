package com.dbfleetops.audit.port;

/** 작업 주체와 대상, 수행 결과를 감사 기록으로 남기는 경계입니다. */
public interface AuditRecorderPort {

    /** 누가 어떤 대상에 수행한 행동인지 기록합니다. 메시지에는 접속 비밀번호나 토큰을 포함하지 않습니다. */
    void record(
            String actor,
            String action,
            String resourceType,
            String resourceId,
            String result,
            String message
    );
}
