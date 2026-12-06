package com.dbfleetops.recovery;

import jakarta.persistence.*;
import lombok.Getter;

@Entity
@Table(indexes=@Index(name="idx_recovery_rule_database",columnList="databaseId"))
@Getter
public class RecoveryRule {
    @Id private String id;
    @Column(nullable=false) private Long databaseId;
    @Column(length=120, nullable=false) private String name;
    @Column(length=8000, nullable=false) private String queryText;
    protected RecoveryRule() {}
    RecoveryRule(String id, Long databaseId, String name, String queryText) {
        this.id=id; this.databaseId=databaseId; this.name=name; this.queryText=queryText;
    }
}
