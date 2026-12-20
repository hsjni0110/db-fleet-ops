package com.dbfleetops.recovery;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.ha.application.PitrTransitionService;
import com.dbfleetops.ha.domain.TransitionGate;
import com.dbfleetops.topology.domain.*;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@SpringBootTest
@Transactional
class PitrTransitionTest {
    private static final String REQUEST_ID = "f8db9186-cb29-4be9-b82b-0c51da244c63";

    @Autowired EntityManager em;
    @Autowired PitrTransitionService transitions;
    @Autowired RecoveryRules rules;
    @Autowired com.dbfleetops.ha.application.TransitionService execution;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void delayedReportKeepsOriginalApprovalDeadline() {
        var recovery = fixture();
        transitions.captureApproval(recovery);
        recovery.approve();
        var run =
                transitions.request(
                        recovery, new PitrTransitionService.Acceptance(REQUEST_ID, true, true));
        var later =
                new PitrTransitionService(
                        em,
                        rules,
                        json,
                        java.time.Clock.fixed(
                                recovery.getApprovalExpiresAt().plusSeconds(60),
                                java.time.ZoneOffset.UTC));
        var cluster = em.find(DatabaseCluster.class, run.getClusterId());
        var result =
                json.valueToTree(
                        Map.of(
                                "pitrVerified",
                                true,
                                "stages",
                                Map.of(
                                        "WRITE_PAUSE_STARTED",
                                                recovery.getApprovedAt().plusSeconds(1).toString(),
                                        "SERVICE_COMMITTED",
                                                recovery.getApprovedAt()
                                                        .plusSeconds(2)
                                                        .toString())));
        assertThat(later.approval(run, cluster, result)).as("기한 내 실제 완료의 지연 보고").isNotNull();
        assertThat(later.rejection(run, cluster)).as("같은 승인으로 새 실행은 거부").contains("만료");
        var expired =
                json.valueToTree(
                        Map.of(
                                "pitrVerified",
                                true,
                                "stages",
                                Map.of(
                                        "WRITE_PAUSE_STARTED",
                                                recovery.getApprovalExpiresAt()
                                                        .minusSeconds(1)
                                                        .toString(),
                                        "SERVICE_COMMITTED",
                                                recovery.getApprovalExpiresAt()
                                                        .plusSeconds(1)
                                                        .toString())));
        assertThat(later.approval(run, cluster, expired)).as("만료 후 실제 전환은 거부").isNull();
    }

    @Test
    void changedApprovalBeforeTaskCreationIsRecordedAsBlocked() {
        var recovery = fixture();
        transitions.captureApproval(recovery);
        recovery.approve();
        var run =
                transitions.request(
                        recovery, new PitrTransitionService.Acceptance(REQUEST_ID, true, true));
        em.find(DatabaseCluster.class, run.getClusterId()).changed();
        var job = em.find(com.dbfleetops.operation.job.domain.OperationJob.class, run.getJobId());
        assertThat(execution.start(job)).contains("토폴로지");
        assertThat(run.getState()).isEqualTo("BLOCKED");
    }

    @Test
    void completedRequestRetryReturnsTheExistingJob() {
        var recovery = fixture();
        transitions.captureApproval(recovery);
        recovery.approve();
        var request = new PitrTransitionService.Acceptance(REQUEST_ID, true, true);
        var first = transitions.request(recovery, request);
        first.restored("{}");
        recovery.switched();
        assertThat(transitions.request(recovery, request).getJobId()).isEqualTo(first.getJobId());
    }

    @Test
    void explicitCurrentApprovalCreatesOnePitrJob() {
        var run = fixture();
        transitions.captureApproval(run);
        run.approve();
        var first =
                transitions.request(
                        run, new PitrTransitionService.Acceptance(REQUEST_ID, true, true));
        var repeated =
                transitions.request(
                        run, new PitrTransitionService.Acceptance(REQUEST_ID, true, true));
        assertThat(repeated.getJobId()).isEqualTo(first.getJobId());
        assertThat(first.getIntent()).isEqualTo(TransitionGate.Intent.PITR_CUTOVER);
        assertThat(first.getTargetInstanceId()).isEqualTo(run.getCandidateId());
        assertThat(first.getRecoveryRunId()).isEqualTo(run.getId());
    }

    @Test
    void queuedRequestCannotConsumeReplacementApproval() {
        var run = fixture();
        transitions.captureApproval(run);
        run.approve();
        transitions.request(run, new PitrTransitionService.Acceptance(REQUEST_ID, true, true));

        run.reverify();
        run.complete(
                run.getCandidateId(),
                "replacement-version",
                List.of(
                        new RecoveryRun.Check("technical", "무결성", "통과", null),
                        new RecoveryRun.Check("rows:stock", "행 수", "1", null)));
        transitions.captureApproval(run);
        run.approve();

        assertThatThrownBy(
                        () ->
                                transitions.request(
                                        run,
                                        new PitrTransitionService.Acceptance(
                                                REQUEST_ID, true, true)))
                .hasMessageContaining("요청 당시 승인");
    }

    @Test
    void changedTopologyCannotUseEarlierApproval() {
        var run = fixture();
        transitions.captureApproval(run);
        run.approve();
        em.find(DatabaseCluster.class, run.getApprovalClusterId()).changed();
        assertThatThrownBy(
                        () ->
                                transitions.request(
                                        run,
                                        new PitrTransitionService.Acceptance(
                                                REQUEST_ID, true, true)))
                .hasMessageContaining("토폴로지");
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.targetDatabaseId=:database",
                                        Long.class)
                                .setParameter("database", run.getDatabaseId())
                                .getSingleResult())
                .isZero();
    }

    @Test
    void verificationAloneCannotCreateCutover() {
        var run = fixture();
        assertThatThrownBy(
                        () ->
                                transitions.request(
                                        run,
                                        new PitrTransitionService.Acceptance(
                                                REQUEST_ID, true, true)))
                .hasMessageContaining("승인");
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.targetDatabaseId=:database",
                                        Long.class)
                                .setParameter("database", run.getDatabaseId())
                                .getSingleResult())
                .isZero();
    }

    @Test
    void exclusionsAndReprocessingMustBeExplicitlyAccepted() {
        var run = fixture();
        transitions.captureApproval(run);
        run.approve();
        assertThatThrownBy(
                        () ->
                                transitions.request(
                                        run,
                                        new PitrTransitionService.Acceptance(
                                                REQUEST_ID, false, true)))
                .hasMessageContaining("제외");
        assertThatThrownBy(
                        () ->
                                transitions.request(
                                        run,
                                        new PitrTransitionService.Acceptance(
                                                REQUEST_ID, true, false)))
                .hasMessageContaining("재처리");
        assertThat(
                        em.createQuery(
                                        "select count(j) from OperationJob j where"
                                                + " j.targetDatabaseId=:database",
                                        Long.class)
                                .setParameter("database", run.getDatabaseId())
                                .getSingleResult())
                .isZero();
    }

    private RecoveryRun fixture() {
        var database =
                ManagedDatabase.register(
                        new RegisterManagedDatabaseRequest(
                                "orders",
                                "source",
                                3306,
                                "orders",
                                DatabaseEngine.MYSQL,
                                "DEV",
                                null,
                                null,
                                null));
        database.assignAgent(1L);
        em.persist(database);
        String sourceId = UUID.randomUUID().toString();
        String sourceUuid = UUID.randomUUID().toString();
        var source =
                new InstanceDeployment(
                        sourceId, "host", "mysql-8.4.13", "credential", database.getId(), 1L);
        source.available("fleetops-db-" + sourceId, sourceUuid, 3306);
        em.persist(source);
        em.persist(DatabaseInstance.managed(sourceId, "host", source.getRuntimeId(), sourceUuid));
        database.linkInstance(sourceId);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        cluster.routingReady("proxy", 3306, 3307);
        em.persist(cluster);
        var run =
                new RecoveryRun(
                        database.getId(),
                        "RESUME_SERVICE",
                        "{\"schema\":\"orders\",\"backupSource\":{\"serverVersion\":\"8.4.13\",\"rules\":[],\"tables\":{\"stock\":1}}}",
                        Map.of("technical", "통과", "rows:stock", "1"));
        run.bindAgent(1L);
        run.start();
        run.verifying();
        run.complete(
                run.getCandidateId(),
                "candidate-version",
                List.of(
                        new RecoveryRun.Check("technical", "무결성", "통과", null),
                        new RecoveryRun.Check("rows:stock", "행 수", "1", null)));
        em.persist(run);
        em.persist(
                DatabaseInstance.recovery(
                        run.getCandidateId(),
                        "host",
                        "fleetops-recovery-" + run.getCandidateId(),
                        UUID.randomUUID().toString()));
        return run;
    }
}
