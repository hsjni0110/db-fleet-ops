package com.dbfleetops.ha.application;

import com.dbfleetops.backup.application.BackupPolicyService;
import com.dbfleetops.backup.domain.BackupArtifact;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.operation.job.domain.JobStatus;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.replication.application.ReplicaService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.application.TopologyService;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceObservation;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
public class ProtectionRebinder {
    private static final Duration SOURCE_FRESHNESS = Duration.ofSeconds(15);
    private final EntityManager em;
    private final BackupPolicyService backups;
    private final ReplicaService replicas;

    public ProtectionRebinder(
            EntityManager em, BackupPolicyService backups, ReplicaService replicas) {
        this.replicas = replicas;
        this.em = em;
        this.backups = backups;
    }

    @Transactional(readOnly = true)
    public java.util.List<String> pending() {
        return em.createQuery(
                        """
                        select r.id from TransitionRun r, DatabaseCluster c
                        where r.clusterId=c.id and r.targetInstanceId=c.primaryInstanceId
                        and r.serviceRestored=true and r.protectionState='DEGRADED'
                        order by r.createdAt
                        """,
                        String.class)
                .setMaxResults(30)
                .getResultList();
    }

    public void tick(String transitionId) {
        var run = em.find(TransitionRun.class, transitionId);
        if (run == null || !run.isServiceRestored()) {
            return;
        }
        var cluster =
                em.find(DatabaseCluster.class, run.getClusterId(), LockModeType.PESSIMISTIC_WRITE);
        if (cluster == null || !cluster.getPrimaryInstanceId().equals(run.getTargetInstanceId())) {
            run.protectionPending("다른 전환으로 Primary가 변경되어 후속 작업 중단");
            return;
        }
        var database =
                em.find(
                        ManagedDatabase.class,
                        cluster.getPrimaryDatabaseId(),
                        LockModeType.PESSIMISTIC_WRITE);
        if (!freshSource(database, cluster, run)) {
            run.protectionPending("새 Primary의 신선한 인스턴스 관측 대기");
            return;
        }
        var policy = backups.get(database.getId());
        if (policy == null || !policy.isEnabled()) {
            repairReplica(run, cluster, false);
            return;
        }
        if (run.getProtectionBackupJobId() == null) {
            if (!em.createQuery(
                            "select r.id from ReplicaDeployment r where r.clusterId=:id and r.state"
                                    + " in ('CREATING','DRAINING')",
                            String.class)
                    .setParameter("id", cluster.getId())
                    .setMaxResults(1)
                    .getResultList()
                    .isEmpty()) {
                run.protectionPending("기존 사본 작업 종료 후 기준 백업 시작 대기");
                return;
            }
            Long jobId =
                    backups.requestTransitionBaseline(
                            database.getId(), run.getId(), run.getTargetInstanceId());
            if (jobId != null) {
                run.attachProtectionBackup(jobId);
            }
        }
        if (!verifiedBaseline(run)) {
            run.protectionPending(
                    run.getProtectionBackupJobId() == null
                            ? "활성 백업 정책 또는 기존 백업 종료 확인 필요"
                            : "새 Primary 백업·격리 복원·로그 수집 확인 필요");
            return;
        }
        repairReplica(run, cluster, true);
    }

    private boolean verifiedBaseline(TransitionRun run) {
        if (run.getProtectionBackupJobId() == null) {
            return false;
        }
        var job = em.find(OperationJob.class, run.getProtectionBackupJobId());
        if (job == null || job.getStatus() != JobStatus.SUCCEEDED) {
            return false;
        }
        return !em.createQuery(
                        """
select a from BackupArtifact a, OperationTask t
where a.id=t.id and t.operationJobId=:job and a.state='AVAILABLE'
and a.sourceInstanceId=:instance and a.sourceUuid=:uuid and a.createdAt>=:restoredAt
""",
                        BackupArtifact.class)
                .setParameter("job", job.getId())
                .setParameter("instance", run.getTargetInstanceId())
                .setParameter("uuid", run.getTargetUuid())
                .setParameter("restoredAt", run.getServiceRestoredAt())
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    private void repairReplica(TransitionRun run, DatabaseCluster cluster, boolean backupVerified) {
        var rows =
                em.createQuery(
                                "select r from ReplicaDeployment r where r.clusterId=:id",
                                ReplicaDeployment.class)
                        .setParameter("id", cluster.getId())
                        .getResultList();
        if (rows.stream()
                .anyMatch(row -> Set.of("CREATING", "DRAINING").contains(row.getState()))) {
            run.protectionPending("기존 사본 생성·배출 종료 대기");
            return;
        }
        long ready =
                rows.stream()
                        .filter(
                                row ->
                                        run.getTargetUuid().equals(row.getSourceUuid())
                                                && row.isEligibleAt(Instant.now()))
                        .count();
        if (ready >= cluster.getTargetReplicas()) {
            if (backupVerified) {
                run.protectionRestored();
            } else {
                run.protectionPending("사본 수 충족 · 활성 백업 정책과 복원 검증 확인 필요");
            }
            return;
        }
        long allocated =
                rows.stream()
                        .filter(
                                row ->
                                        !Set.of("STOPPED", "BLOCKED", "PRIMARY")
                                                .contains(row.getState()))
                        .count();
        if (allocated >= cluster.getMaximumReplicas()) {
            run.protectionPending("보존 사본을 포함한 예약 상한 도달 · 운영자 확인 필요");
            return;
        }
        for (int slot = 0; slot < cluster.getTargetReplicas(); slot++) {
            String id =
                    UUID.nameUUIDFromBytes(
                                    (run.getId() + ":replica:" + slot)
                                            .getBytes(StandardCharsets.UTF_8))
                            .toString();
            var previous = em.find(ReplicaDeployment.class, id);
            if (previous != null) {
                if (Set.of("BLOCKED", "QUARANTINED", "STOPPED").contains(previous.getState())) {
                    run.protectionPending("사본 보충 작업 종료 상태 확인 필요 · Job #" + previous.getJobId());
                    return;
                }
                continue;
            }
            var created =
                    replicas.replaceMissing(
                            cluster.getId(),
                            new ReplicaService.Create(
                                    id,
                                    cluster.getHostId(),
                                    run.getTargetInstanceId(),
                                    "INSTANCE_USER_DATA"));
            run.protectionPending("사본 보충 대기 · Job #" + created.jobId());
            return;
        }
        run.protectionPending("새 Primary의 사본 동기화 또는 백업 검증 대기");
    }

    private boolean freshSource(
            ManagedDatabase database, DatabaseCluster cluster, TransitionRun run) {
        if (database == null || !run.getTargetInstanceId().equals(database.getInstanceId())) {
            return false;
        }
        var instance = em.find(DatabaseInstance.class, database.getInstanceId());
        var observation = em.find(InstanceObservation.class, database.getId());
        return instance != null
                && run.getTargetUuid().equals(instance.getServerUuid())
                && observation != null
                && "UP".equals(observation.getStatus())
                && Objects.equals(observation.getInstanceId(), instance.getId())
                && Objects.equals(observation.getObserverHostId(), cluster.getHostId())
                && Objects.equals(
                        observation.getTargetVersion(), TopologyService.targetVersion(database))
                && observation.getObservedAt().isAfter(Instant.now().minus(SOURCE_FRESHNESS));
    }
}
