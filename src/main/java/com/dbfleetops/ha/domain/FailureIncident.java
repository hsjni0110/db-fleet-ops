package com.dbfleetops.ha.domain;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Getter
public class FailureIncident {
    @ElementCollection(fetch = FetchType.EAGER)
    private java.util.List<String> probeIds = new java.util.ArrayList<>();

    @Id private String id;

    @Column(unique = true)
    private String openKey;

    private String clusterId;
    private long topologyVersion;
    private long policyVersion;
    private long jobPolicyVersion;

    @Column(length = 2000)
    private String jobDecisionReason;

    private Instant jobDecisionAt;

    @Enumerated(EnumType.STRING)
    private FailoverStrategy jobStrategy = FailoverStrategy.LOSSLESS;

    @jakarta.persistence.Column(nullable = false, columnDefinition = "boolean default false")
    private boolean jobDataLossAccepted;

    @Column(unique = true)
    private Long jobId;

    private String state;
    private boolean mutationStarted;
    private Instant observedAt;

    @Column(length = 2000)
    private String reason;

    protected FailureIncident() {}

    public FailureIncident(
            String clusterId, long topologyVersion, long policyVersion, String reason) {
        id = UUID.randomUUID().toString();
        openKey = clusterId + ":" + topologyVersion;
        this.clusterId = clusterId;
        this.topologyVersion = topologyVersion;
        this.policyVersion = policyVersion;
        this.state = "CONFIRMED";
        observe(reason);
    }

    public FailoverStrategy getJobStrategy() {
        return jobStrategy == null ? FailoverStrategy.LOSSLESS : jobStrategy;
    }

    public void evidence(java.util.List<String> ids) {
        probeIds.clear();
        probeIds.addAll(ids);
    }

    public void attachJob(Long jobId, long policyVersion) {
        if (this.jobId == null) {
            jobDecisionReason = reason;
            jobDecisionAt = Instant.now();
        }
        this.jobId = jobId;
        this.jobPolicyVersion = policyVersion;
    }

    public void attachJob(Long jobId, HAPolicy policy) {
        attachJob(jobId, policy.version());
        jobStrategy = policy.strategy();
        jobDataLossAccepted = policy.dataLossAccepted();
    }

    public void observe(String reason) {
        this.reason = reason;
        observedAt = Instant.now();
    }

    public void beginMutation() {
        mutationStarted = true;
        state = "TRANSITIONING";
    }

    public void resolve() {
        state = "RESOLVED";
        openKey = null;
    }

    public void transitionStopped(boolean confirmedNoMutation, String reason) {
        state = confirmedNoMutation ? "BLOCKED" : "REQUIRES_INSPECTION";
        if (!confirmedNoMutation) {
            mutationStarted = true;
        }
        observe(reason);
    }

    public void transitionRestored() {
        state = "SERVICE_RESTORED";
        mutationStarted = true;
        openKey = null;
    }
}
