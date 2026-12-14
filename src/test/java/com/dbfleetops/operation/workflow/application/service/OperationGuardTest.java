package com.dbfleetops.operation.workflow.application.service;

import static com.dbfleetops.operation.workflow.application.service.OperationGuard.*;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

class OperationGuardTest {
    private final OperationGuard guard = new OperationGuard();

    private OperationIntent intent(Kind kind) {
        return new OperationIntent(kind, "host", "instance", "v2", "request", Resources.NONE);
    }

    private ResourceSnapshot snapshot(
            boolean owned, String host, String version, List<Kind> active) {
        return new ResourceSnapshot(
                owned, host, version, true, active, new Resources(2, 2048, 4096), Resources.NONE);
    }

    @Test
    void foreignHostAndExternalDeleteAreDenied() {
        assertThat(
                        guard.evaluate(
                                        intent(Kind.RETIRE),
                                        snapshot(false, "host", "v2", List.of()))
                                .allowed())
                .isFalse();
        assertThat(
                        guard.evaluate(
                                        intent(Kind.RETIRE),
                                        snapshot(true, "other", "v2", List.of()))
                                .allowed())
                .isFalse();
        assertThat(
                        guard.evaluate(intent(Kind.RETIRE), snapshot(true, "host", "v2", List.of()))
                                .allowed())
                .isTrue();
    }

    @Test
    void staleVersionAndUnknownObservationBlockMutation() {
        assertThat(
                        guard.evaluate(
                                        intent(Kind.CONFIGURE),
                                        snapshot(true, "host", "v1", List.of()))
                                .allowed())
                .isFalse();
        var unknown =
                new ResourceSnapshot(
                        true, "host", "v2", false, List.of(), Resources.NONE, Resources.NONE);
        assertThat(guard.evaluate(intent(Kind.CONFIGURE), unknown).allowed()).isFalse();
    }

    @Test
    void conflictMatrixPreservesObservationAndBlocksUnsafeTransitions() {
        record Row(Kind incoming, Kind active, boolean allowed) {}
        var rows =
                List.of(
                        new Row(Kind.OBSERVE, Kind.BACKUP, true),
                        new Row(Kind.DIAGNOSE, Kind.BACKUP, true),
                        new Row(Kind.BACKUP, Kind.TRANSITION, false),
                        new Row(Kind.TRANSITION, Kind.BACKUP, false),
                        new Row(Kind.RESTORE, Kind.BACKUP, true),
                        new Row(Kind.SEED, Kind.BACKUP, true),
                        new Row(Kind.SEED, Kind.CONFIGURE, false),
                        new Row(Kind.CONFIGURE, Kind.SEED, false),
                        new Row(Kind.SEED, Kind.SEED, false),
                        new Row(Kind.CONFIGURE, Kind.TRANSITION, false),
                        new Row(Kind.TRANSITION, Kind.CONFIGURE, false),
                        new Row(Kind.TRANSITION, Kind.SEED, false),
                        new Row(Kind.SEED, Kind.TRANSITION, false),
                        new Row(Kind.RETIRE, Kind.BACKUP, false),
                        new Row(Kind.BACKUP, Kind.RETIRE, false),
                        new Row(Kind.TRANSITION, Kind.TRANSITION, false));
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
                        Kind.RESTORE,
                        "host",
                        "instance",
                        "v2",
                        "request",
                        new Resources(1, 1024, 5000));
        assertThat(guard.evaluate(request, snapshot(true, "host", "v2", List.of())).allowed())
                .isFalse();
    }
}
