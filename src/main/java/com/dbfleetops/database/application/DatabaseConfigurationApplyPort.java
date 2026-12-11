package com.dbfleetops.database.application;

import com.dbfleetops.database.dto.ConfigurationApplyCommandResult;
import com.dbfleetops.policy.domain.ConfigurationEngineType;
import com.dbfleetops.policy.domain.ParameterValueType;

/** 엔진별 DB 설정 변경을 실행하는 경계입니다. */
public interface DatabaseConfigurationApplyPort {

    /** 이 구현이 설정을 변경할 수 있는 DB 엔진을 반환합니다. */
    ConfigurationEngineType supports();

    /** 허용된 전역 설정 하나를 지정한 타입과 값으로 변경하고 적용 결과를 반환합니다. */
    ConfigurationApplyCommandResult applyGlobalParameter(Long databaseId, String parameterName,
            String targetValue, ParameterValueType valueType);
}
