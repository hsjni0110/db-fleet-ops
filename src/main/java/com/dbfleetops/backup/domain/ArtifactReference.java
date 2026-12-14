package com.dbfleetops.backup.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import lombok.Getter;

@Entity
@Getter
@Table(indexes = @Index(name = "idx_artifact_reference", columnList = "artifactId"))
public class ArtifactReference {
    @Id private String id;
    private Long artifactId;
    private String owner;

    protected ArtifactReference() {}

    public ArtifactReference(Long artifactId, String owner) {
        id = artifactId + ":" + owner;
        this.artifactId = artifactId;
        this.owner = owner;
    }
}
