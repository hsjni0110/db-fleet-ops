package com.dbfleetops.health.port;

import com.dbfleetops.health.domain.DatabaseHealth;

/** 서버 설정에 지정된 기본 대상 DB의 연결 상태를 확인하는 경계입니다. */
public interface DatabaseHealthProbe {
    
    /** 기본 대상 DB에 접속을 시도하여 연결 상태와 실패 원인을 반환합니다. */
    DatabaseHealth check();
}
