package com.dbfleetops.topology.domain;

import jakarta.persistence.*;

import lombok.Getter;

/** 논리 DB의 서비스 권한을 보존하여 원본 장애 시에도 승격 대상에 복원합니다. */
@Entity
@Getter
public class ServiceAccountPolicy {
    @Id private Long databaseId;

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String grantsJson;

    private boolean compatible;
    private String executionId;

    protected ServiceAccountPolicy() {}

    public ServiceAccountPolicy(Long databaseId) {
        this.databaseId = databaseId;
    }

    public void observed(String executionId, String grantsJson, boolean compatible) {
        this.executionId = executionId;
        this.grantsJson = grantsJson;
        this.compatible = compatible;
    }
}
