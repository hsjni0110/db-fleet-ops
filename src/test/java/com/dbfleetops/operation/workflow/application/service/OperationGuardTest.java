package com.dbfleetops.operation.workflow.application.service;

import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.operation.workflow.domain.OperationKind;
import com.dbfleetops.operation.workflow.domain.ResourceRequirements;

import org.junit.jupiter.api.Test;

import java.util.List;

class OperationGuardTest {
    private final OperationGuard guard = new OperationGuard();

    private OperationIntent intent(OperationKind kind) {
        return new OperationIntent(
                kind, "host", "instance", "v2", "request", ResourceRequirements.NONE);
    }

    private ResourceSnapshot snapshot(
            boolean owned, String host, String version, List<OperationKind> active) {
        return new ResourceSnapshot(
                owned,
                host,
                version,
                true,
                active,
                new ResourceRequirements(2, 2048, 4096),
                ResourceRequirements.NONE);
    }

    @Test
    void foreignHostAndExternalDeleteAreDenied() {
        assertThat(
                        guard.evaluate(
                                        intent(OperationKind.RETIRE),
                                        snapshot(false, "host", "v2", List.of()))
                                .allowed())
                .isFalse();
        assertThat(
                        guard.evaluate(
                                        intent(OperationKind.RETIRE),
                                        snapshot(true, "other", "v2", List.of()))
                                .allowed())
                .isFalse();
        assertThat(
                        guard.evaluate(
                                        intent(OperationKind.RETIRE),
                                        snapshot(true, "host", "v2", List.of()))
                                .allowed())
                .isTrue();
    }

    @Test
    void staleVersionAndUnknownObservationBlockMutation() {
        assertThat(
                        guard.evaluate(
                                        intent(OperationKind.CONFIGURE),
                                        snapshot(true, "host", "v1", List.of()))
                                .allowed())
                .isFalse();
        var unknown =
                new ResourceSnapshot(
                        true,
                        "host",
                        "v2",
                        false,
                        List.of(),
                        ResourceRequirements.NONE,
                        ResourceRequirements.NONE);
        assertThat(guard.evaluate(intent(OperationKind.CONFIGURE), unknown).allowed()).isFalse();
    }

    @Test
    void conflictMatrixPreservesObservationAndBlocksUnsafeTransitions() {
        record Row(OperationKind incoming, OperationKind active, boolean allowed) {}
        var rows =
                List.of(
                        new Row(OperationKind.OBSERVE, OperationKind.BACKUP, true),
                        new Row(OperationKind.DIAGNOSE, OperationKind.BACKUP, true),
                        new Row(OperationKind.BACKUP, OperationKind.TRANSITION, false),
                        new Row(OperationKind.TRANSITION, OperationKind.BACKUP, false),
                        new Row(OperationKind.RESTORE, OperationKind.BACKUP, true),
                        new Row(OperationKind.SEED, OperationKind.BACKUP, true),
                        new Row(OperationKind.SEED, OperationKind.CONFIGURE, false),
                        new Row(OperationKind.CONFIGURE, OperationKind.SEED, false),
                        new Row(OperationKind.SEED, OperationKind.SEED, false),
                        new Row(OperationKind.CONFIGURE, OperationKind.TRANSITION, false),
                        new Row(OperationKind.TRANSITION, OperationKind.CONFIGURE, false),
                        new Row(OperationKind.TRANSITION, OperationKind.SEED, false),
                        new Row(OperationKind.SEED, OperationKind.TRANSITION, false),
                        new Row(OperationKind.RETIRE, OperationKind.BACKUP, false),
                        new Row(OperationKind.BACKUP, OperationKind.RETIRE, false),
                        new Row(OperationKind.TRANSITION, OperationKind.TRANSITION, false));
        for (var row : rows)
            assertThat(
                            guard.evaluate(
                                            intent(row.incoming()),
                                            snapshot(true, "host", "v2", List.of(row.active())))
                                    .allowed())
                    .as(row.toString())
                    .isEqualTo(row.allowed());
    }

    @Test
    void exhaustedOrInvalidBudgetBlocksAllocation() {
        var request =
                new OperationIntent(
                        OperationKind.RESTORE,
                        "host",
                        "instance",
                        "v2",
                        "request",
                        new ResourceRequirements(1, 1024, 5000));
        assertThat(guard.evaluate(request, snapshot(true, "host", "v2", List.of())).allowed())
                .isFalse();
    }
}
