package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.ha.application.TransitionService;
import com.dbfleetops.ha.domain.FailureIncident;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.ha.domain.TransitionRun;
import com.dbfleetops.operation.job.domain.JobType;
import com.dbfleetops.operation.job.domain.OperationJob;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

@SpringBootTest
@Transactional
class TransitionResultTest {
    @Autowired EntityManager em;
    @Autowired TransitionService transitions;
    @Autowired ObjectMapper json;

    @ParameterizedTest
    @CsvSource({
        "true,true,false,none",
        "false,true,false,none",
        "true,false,false,none",
        "true,true,true,none",
        "true,true,true,candidateSetVerified",
        "true,true,true,relayLogApplied",
        "true,true,true,fenced",
        "true,true,true,wholeSeedVerified",
        "true,true,true,strategy",
        "true,true,true,consent",
        "true,true,false,wrongStrategy"
    })
    void successfulTransitionRequiresExistingTarget(
            boolean targetExists, boolean bindingMatches, boolean bestEffort, String missing)
            throws Exception {
        var database =
                com.dbfleetops.database.domain.ManagedDatabase.register(
                        new com.dbfleetops.database.domain.DatabaseRegistration(
                                "orders",
                                "source",
                                3306,
                                "orders",
                                com.dbfleetops.database.domain.DatabaseEngine.MYSQL,
                                "test",
                                null,
                                null,
                                null));
        em.persist(database);
        String sourceId = UUID.randomUUID().toString();
        String targetId = UUID.randomUUID().toString();
        var source =
                new InstanceDeployment(
                        sourceId, "host", "mysql-8.4.13", "credential", database.getId(), 1L);
        source.available("source-runtime", "source-uuid", 3306);
        em.persist(source);
        database.linkInstance(sourceId);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        var formerReplica =
                new com.dbfleetops.replication.domain.ReplicaDeployment(
                        sourceId, cluster.getId(), "host", "older-source", 1L);
        formerReplica.seeded("source-runtime", "source-uuid", 0, "{}");
        formerReplica.promoted();
        em.persist(formerReplica);
        var candidate =
                new com.dbfleetops.replication.domain.ReplicaDeployment(
                        targetId, cluster.getId(), "host", "source-uuid", 2L);
        candidate.seeded("target-runtime", "target-uuid", 0, "{}");
        em.persist(candidate);
        em.persist(
                com.dbfleetops.topology.domain.DatabaseInstance.managed(
                        targetId, "host", "target-runtime", "target-uuid"));
        var incident = new FailureIncident(cluster.getId(), 1, 1, "장애 확인");
        em.persist(incident);
        var job =
                OperationJob.create(
                        JobType.TRANSITION,
                        database.getId(),
                        "ha-controller",
                        incident.getId(),
                        incident.getId(),
                        LocalDateTime.now());
        em.persist(job);
        incident.attachJob(job.getId(), 1);
        job.start("worker", LocalDateTime.now(), LocalDateTime.now().plusMinutes(1));
        var run =
                new TransitionRun(
                        incident.getId(),
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.HA_FAILOVER,
                        sourceId,
                        "source-uuid",
                        targetId,
                        "target-uuid",
                        1,
                        1);
        if (bestEffort && !missing.equals("consent")) {
            var policy = com.dbfleetops.ha.domain.HAPolicy.defaults(true);
            run.snapshotPolicy(
                    new com.dbfleetops.ha.domain.HAPolicy(
                            true,
                            policy.interval(),
                            policy.sqlTimeout(),
                            policy.freshness(),
                            3,
                            2,
                            1,
                            com.dbfleetops.ha.domain.FailoverStrategy.BEST_EFFORT,
                            true));
        }
        run.beginMutation();
        incident.beginMutation();
        em.persist(run);
        var task =
                OperationTask.createForJob(
                        1L, job.getId(), OperationTaskType.MYSQL_TRANSITION, "{}");
        em.persist(task);
        task.captureTarget(
                com.dbfleetops.topology.application.TopologyService.targetVersion(database),
                sourceId);
        task.acquire(LocalDateTime.now(), LocalDateTime.now().plusMinutes(1));
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("transitionId", run.getId());
        result.put("sourceUuid", "source-uuid");
        result.put("targetUuid", "target-uuid");
        result.put("verified", true);
        result.put("serviceRestored", true);
        result.put("fenced", true);
        result.put("finalGtid", "source:1-10");
        result.put("wholeSeedVerified", true);
        result.put("finalGtidIncluded", true);
        result.put("errantFree", true);
        if (missing.equals("wrongStrategy")) result.put("strategy", "BEST_EFFORT");
        if (bestEffort) {
            result.put("strategy", "BEST_EFFORT");
            result.put("dataLossPossible", true);
            result.put("finalGtid", "");
            result.put("finalGtidIncluded", false);
            result.put("errantFree", false);
            result.put("candidateSetVerified", true);
            result.put("relayLogApplied", true);
            if (!missing.equals("none")) result.remove(missing);
        }
        task.acceptSuccessReport(
                1,
                UUID.randomUUID().toString(),
                "fingerprint",
                json.writeValueAsString(result),
                LocalDateTime.now());
        if (!targetExists) {
            em.remove(em.find(com.dbfleetops.topology.domain.DatabaseInstance.class, targetId));
        }
        if (!bindingMatches)
            database.changeConnection("changed-host", 3307, "orders", database.getEngine());
        transitions.applyTaskResult(task, true);
        if (!targetExists || !bindingMatches || !missing.equals("none")) {
            assertThat(run.getState()).isEqualTo("REQUIRES_INSPECTION");
            assertThat(cluster.getPrimaryInstanceId()).isEqualTo(sourceId);
            return;
        }
        assertThat(run.isServiceRestored()).isTrue();
        assertThat(incident.getState()).isEqualTo("SERVICE_RESTORED");
        assertThat(incident.getOpenKey()).isNull();
        assertThat(formerReplica.getState()).isEqualTo("STOPPED");
        assertThat(candidate.getState()).isEqualTo("PRIMARY");
        long promotedVersion = cluster.getTopologyVersion();
        transitions.applyTaskResult(task, false);
        assertThat(cluster.getTopologyVersion()).isEqualTo(promotedVersion);
        assertThat(run.isServiceRestored()).isTrue();
        assertThat(incident.getState()).isEqualTo("SERVICE_RESTORED");
    }

    @ParameterizedTest
    @CsvSource({
        "false,true,REQUIRES_INSPECTION",
        "true,false,REQUIRES_INSPECTION",
        "true,true,BLOCKED"
    })
    void resultProofControlsReservationAndIncident(
            boolean taskReportedSuccess, boolean matching, String expectedState) throws Exception {
        String sourceId = UUID.randomUUID().toString();
        String targetId = UUID.randomUUID().toString();
        var source = new InstanceDeployment(sourceId, "host", "mysql-8.4.13", "credential", 1L, 1L);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        var incident = new FailureIncident(cluster.getId(), 1, 1, "장애 확인");
        em.persist(incident);
        String id = incident.getId();
        var job =
                OperationJob.create(
                        JobType.TRANSITION, 1L, "operator", id, id, LocalDateTime.now());
        em.persist(job);
        incident.attachJob(job.getId(), 1);
        job.start("worker", LocalDateTime.now(), LocalDateTime.now().plusMinutes(1));
        var run =
                new TransitionRun(
                        id,
                        cluster.getId(),
                        job.getId(),
                        TransitionGate.Intent.HA_FAILOVER,
                        sourceId,
                        "source-uuid",
                        targetId,
                        "target-uuid",
                        1,
                        1);
        em.persist(run);
        var task =
                OperationTask.createForJob(
                        1L, job.getId(), OperationTaskType.MYSQL_TRANSITION, "{}");
        em.persist(task);
        task.acquire(LocalDateTime.now(), LocalDateTime.now().plusMinutes(1));
        task.acceptSuccessReport(
                1,
                UUID.randomUUID().toString(),
                "fingerprint",
                json.writeValueAsString(
                        Map.of(
                                "transitionId",
                                matching ? id : "another-transition",
                                "sourceUuid",
                                "source-uuid",
                                "targetUuid",
                                "target-uuid",
                                "verified",
                                true,
                                "mutationStarted",
                                false)),
                LocalDateTime.now());
        for (String suffix : new String[] {"", "-target"}) {
            em.persist(
                    new OperationReservation(
                            "task-" + task.getId() + suffix,
                            "host",
                            suffix.isEmpty() ? sourceId : targetId,
                            OperationKind.TRANSITION,
                            ResourceRequirements.NONE));
        }
        transitions.applyTaskResult(task, taskReportedSuccess);
        em.flush();
        em.clear();
        for (String suffix : new String[] {"", "-target"}) {
            var reservation = em.find(OperationReservation.class, "task-" + task.getId() + suffix);
            if ("BLOCKED".equals(expectedState)) {
                assertThat(reservation).as("변경 전 중단을 입증한 실행 예약 해제").isNull();
            } else {
                assertThat(reservation).as("신원과 실제 종료를 입증하지 못한 실행 예약 유지").isNotNull();
                assertThat(reservation.isUncertain()).isTrue();
            }
        }
        assertThat(em.find(TransitionRun.class, id).getState()).isEqualTo(expectedState);
        assertThat(em.find(FailureIncident.class, id).getState()).isEqualTo(expectedState);
        assertThat(em.find(FailureIncident.class, id).isMutationStarted())
                .isEqualTo(!"BLOCKED".equals(expectedState));
        assertThat(em.find(DatabaseCluster.class, cluster.getId()).getPrimaryInstanceId())
                .isEqualTo(sourceId);
    }
}
