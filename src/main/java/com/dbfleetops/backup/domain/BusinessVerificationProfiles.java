package com.dbfleetops.backup.domain;

import java.util.List;
import java.util.Optional;

/** 백업 복원 시 사용할 업무 규칙 프로필을 조회하는 경계입니다. */
public interface BusinessVerificationProfiles {
    /** 프로필 키에 해당하는 규칙을 찾으며, 등록되지 않은 키는 빈 값을 반환합니다. */
    Optional<BusinessVerificationProfile> find(String key);

    /** 사용 가능한 업무 규칙 프로필 목록을 반환합니다. */
    List<BusinessVerificationProfile> findAll();
}
