package com.dbfleetops.ha.application;

import com.dbfleetops.ha.domain.*;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.topology.domain.DatabaseCluster;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;

/** 클러스터 잠금과 유일성 제약으로 같은 장애 사건을 기존 Job에 한 번만 연결한다. */
@Service
@Transactional
public class FailoverCoordinator {
    private final EntityManager em;

    public record View(String incidentId, Long jobId, String state) {}

    public FailoverCoordinator(EntityManager em) {
        this.em = em;
    }

    public void configure(String clusterId, boolean enabled) {
        requireCluster(clusterId);
        var configuration = em.find(HAConfiguration.class, clusterId);
        if (configuration == null) {
            configuration = new HAConfiguration(clusterId);
            em.persist(configuration);
        }
        configuration.configure(enabled);
    }

    public void configure(String clusterId, HAPolicy policy) {
        requireCluster(clusterId);
        var configuration = em.find(HAConfiguration.class, clusterId);
        if (configuration == null) {
            configuration = new HAConfiguration(clusterId);
            em.persist(configuration);
        }
        configuration.configure(policy);
    }

    /** 정책 읽기·버전 검증·부분 갱신을 같은 클러스터 잠금 안에서 수행합니다. */
    public HAPolicy configure(
            String clusterId,
            Long expectedVersion,
            java.util.function.UnaryOperator<HAPolicy> update) {
        requireCluster(clusterId);
        var configuration = em.find(HAConfiguration.class, clusterId);
        var current = configuration == null ? HAPolicy.defaults(false) : configuration.policy();
        if (expectedVersion != null && expectedVersion != current.version())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "정책이 변경되었습니다. 최신 설정을 확인하세요.");
        var updated = update.apply(current);
        if (configuration == null) {
            configuration = new HAConfiguration(clusterId);
            configuration.configure(current);
            em.persist(configuration);
        }
        configuration.configure(updated);
        return configuration.policy();
    }

    public View record(String clusterId, long policyVersion, FailureAssessment assessment) {
        Long lockedJobId = lockExistingJob(clusterId, assessment.topologyVersion());
        var cluster = requireCluster(clusterId);
        var configuration =
                em.find(HAConfiguration.class, clusterId, LockModeType.PESSIMISTIC_WRITE);
        if (configuration == null
                || configuration.getPolicyVersion() != policyVersion
                || cluster.getTopologyVersion() != assessment.topologyVersion()) {
            return new View(null, null, "UNKNOWN");
        }
        var incidents =
                em.createQuery(
                                "select i from FailureIncident i where i.openKey=:key",
                                FailureIncident.class)
                        .setParameter("key", clusterId + ":" + cluster.getTopologyVersion())
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultList();
        var incident = incidents.isEmpty() ? null : incidents.getFirst();
        if (incident != null) {
            // MySQL REPEATABLE READ의 이전 스냅샷이나 영속성 컨텍스트가 완료 상태를 덮어쓰지 않도록
            // Job → Cluster 잠금 뒤 현재 사건을 다시 읽습니다.
            if (!java.util.Objects.equals(lockedJobId, incident.getJobId())) return view(incident);
            em.refresh(incident, LockModeType.PESSIMISTIC_WRITE);
        }
        if (assessment.state() == FailureAssessment.State.HEALTHY && incident != null) {
            // 잠금 대기 중 새 사건이 만들어졌다면 다음 관측에서 Job부터 다시 잠근다.
            if (!java.util.Objects.equals(lockedJobId, incident.getJobId())) return view(incident);
            return resolveBeforeMutation(incident);
        }
        if (assessment.state() != FailureAssessment.State.CONFIRMED) {
            return incident == null
                    ? new View(null, null, assessment.state().name())
                    : view(incident);
        }
        // 변경 전 중단이 확인된 이전 시도만 닫고 새 정책의 별도 실행 이력을 만듭니다.
        if (incident != null
                && java.util.Objects.equals(lockedJobId, incident.getJobId())
                && "BLOCKED".equals(incident.getState())
                && !incident.isMutationStarted()
                && incident.getJobPolicyVersion() != policyVersion) {
            var previousRun =
                    em.find(TransitionRun.class, incident.getId(), LockModeType.PESSIMISTIC_WRITE);
            var previousJob = em.find(OperationJob.class, incident.getJobId());
            if (previousRun != null
                    && "BLOCKED".equals(previousRun.getState())
                    && !previousRun.isMutationStarted()
                    && previousJob != null
                    && previousJob.getStatus()
                            == com.dbfleetops.operation.job.domain.JobStatus.FAILED) {
                incident.resolve();
                em.flush();
                incident = null;
            }
        }
        if (incident == null) {
            incident =
                    new FailureIncident(
                            clusterId,
                            cluster.getTopologyVersion(),
                            policyVersion,
                            assessment.reason());
            em.persist(incident);
        }
        incident.observe(assessment.reason());
        incident.evidence(assessment.probeIds());
        if (configuration.isEnabled()
                && assessment.automaticRequestAllowed()
                && incident.getJobId() == null) {
            var job =
                    OperationJob.create(
                            JobType.TRANSITION,
                            cluster.getPrimaryDatabaseId(),
                            "ha-controller",
                            incident.getId(),
                            incident.getId(),
                            LocalDateTime.now());
            em.persist(job);
            em.flush();
            incident.attachJob(job.getId(), configuration.policy());
        }
        return view(incident);
    }

    @Transactional(readOnly = true)
    public HAPolicy policy(String clusterId) {
        if (em.find(DatabaseCluster.class, clusterId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "클러스터가 없습니다.");
        }
        var configuration = em.find(HAConfiguration.class, clusterId);
        return configuration == null ? HAPolicy.defaults(false) : configuration.policy();
    }

    @Transactional(readOnly = true)
    public java.util.List<FailureIncident> incidents(String clusterId) {
        policy(clusterId);
        return em.createQuery(
                        "select i from FailureIncident i where i.clusterId=:id order by"
                                + " i.observedAt desc",
                        FailureIncident.class)
                .setParameter("id", clusterId)
                .setMaxResults(30)
                .getResultList();
    }

    /** Job 실행 경로와 동일하게 Job → Cluster 순서로 잠근다. */
    private Long lockExistingJob(String clusterId, long topologyVersion) {
        var ids =
                em.createQuery(
                                "select i.jobId from FailureIncident i where i.openKey=:key and"
                                        + " i.jobId is not null",
                                Long.class)
                        .setParameter("key", clusterId + ":" + topologyVersion)
                        .getResultList();
        if (ids.isEmpty()) return null;
        Long id = ids.getFirst();
        em.find(OperationJob.class, id, LockModeType.PESSIMISTIC_WRITE);
        return id;
    }

    private View resolveBeforeMutation(FailureIncident incident) {
        if (!incident.isMutationStarted()) {
            if (incident.getJobId() != null) {
                em.find(OperationJob.class, incident.getJobId()).requestCancellation();
            }
            incident.resolve();
        }
        return view(incident);
    }

    private DatabaseCluster requireCluster(String clusterId) {
        var cluster = em.find(DatabaseCluster.class, clusterId, LockModeType.PESSIMISTIC_WRITE);
        if (cluster == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "클러스터가 없습니다.");
        return cluster;
    }

    private View view(FailureIncident incident) {
        return new View(incident.getId(), incident.getJobId(), incident.getState());
    }
}
