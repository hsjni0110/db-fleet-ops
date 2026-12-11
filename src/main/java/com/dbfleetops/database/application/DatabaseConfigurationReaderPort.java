package com.dbfleetops.database.application;

import com.dbfleetops.database.dto.DatabaseConfigurationItem;
import com.dbfleetops.policy.domain.ConfigurationEngineType;

import java.util.List;

/** 설정 기준과 비교할 실제 DB 설정값을 수집하는 경계입니다. */
public interface DatabaseConfigurationReaderPort {

    /** 이 구현이 설정을 읽을 수 있는 DB 엔진을 반환합니다. */
    ConfigurationEngineType supports();

    /** 등록된 DB에 접속하여 현재 설정 항목과 값을 수집합니다. */
    List<DatabaseConfigurationItem> collectConfiguration(Long databaseId);
}
