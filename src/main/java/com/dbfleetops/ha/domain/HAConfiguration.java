package com.dbfleetops.ha.domain;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.Getter;

@Entity
@Table(name = "ha_configuration")
@Getter
public class HAConfiguration {
    @Id private String clusterId;
    private boolean enabled;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    private FailoverStrategy strategy = FailoverStrategy.LOSSLESS;

    @jakarta.persistence.Column(nullable = false, columnDefinition = "boolean default false")
    private boolean dataLossAccepted;

    private long policyVersion;
    private long intervalMillis = 2000;
    private long sqlTimeoutMillis = 1000;
    private long freshnessMillis = 6000;
    private int failureThreshold = 3;
    private int recoveryThreshold = 2;

    protected HAConfiguration() {}

    public HAConfiguration(String clusterId) {
        this.clusterId = clusterId;
    }

    public void configure(boolean enabled) {
        this.enabled = enabled;
        policyVersion++;
    }

    public void configure(HAPolicy policy) {
        enabled = policy.enabled();
        strategy = policy.strategy();
        dataLossAccepted = policy.dataLossAccepted();
        intervalMillis = policy.interval().toMillis();
        sqlTimeoutMillis = policy.sqlTimeout().toMillis();
        freshnessMillis = policy.freshness().toMillis();
        failureThreshold = policy.failureThreshold();
        recoveryThreshold = policy.recoveryThreshold();
        policyVersion++;
    }

    public HAPolicy policy() {
        return new HAPolicy(
                enabled,
                java.time.Duration.ofMillis(intervalMillis),
                java.time.Duration.ofMillis(sqlTimeoutMillis),
                java.time.Duration.ofMillis(freshnessMillis),
                failureThreshold,
                recoveryThreshold,
                Math.max(1, policyVersion),
                strategy,
                dataLossAccepted);
    }
}
