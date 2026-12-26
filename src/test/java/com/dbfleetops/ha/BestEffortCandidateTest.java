package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.ha.application.TransitionService;
import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

class BestEffortCandidateTest {
    private static final String UUID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private final EntityManager em = mock(EntityManager.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TransitionService transitions =
            new TransitionService(em, json, null, null, null, null);

    @Test
    void receivedRelayLogParticipatesInMostCompleteCandidateSelection() throws Exception {
        var first = candidate("1-5", "", Instant.now());
        var second = candidate("1-3", "4-8", Instant.now());
        assertThat(select(List.of(first, second))).isSameAs(second);
    }

    @Test
    void tenSecondReplicaObservationRemainsFreshIndependentlyOfHaSqlPolicy() throws Exception {
        var candidate = candidate("1-5", "", Instant.now().minusSeconds(10));
        assertThat(select(List.of(candidate))).isSameAs(candidate);
    }

    @Test
    void divergentCandidatesBlockInsteadOfChoosingByIdentifier() throws Exception {
        var first = candidate("1-5", "", Instant.now());
        var second = candidate("1-3:6", "", Instant.now());
        assertThatThrownBy(() -> select(List.of(first, second)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingOrStaleCandidateObservationBlocksTheWholeSet() throws Exception {
        var first = candidate("1-5", "", Instant.now());
        var stale = candidate("1-3", "", Instant.now().minusSeconds(16));
        assertThatThrownBy(() -> select(List.of(first, stale)))
                .isInstanceOf(IllegalArgumentException.class);
        var missing = candidate("1-3", "", Instant.now());
        ReflectionTestUtils.setField(missing, "observationJson", "{}");
        assertThatThrownBy(() -> select(List.of(first, missing)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ReplicaDeployment candidate(String executed, String received, Instant at)
            throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        var replica = new ReplicaDeployment(id, "cluster", "host", UUID, 1L);
        replica.seeded("runtime-" + id, id, 0, "{}");
        replica.observe(
                false,
                "source stopped",
                json.writeValueAsString(
                        Map.of(
                                "sourceUuid",
                                UUID,
                                "serverUuid",
                                id,
                                "executedGtid",
                                UUID + ":" + executed,
                                "receivedGtid",
                                received.isEmpty() ? "" : UUID + ":" + received)),
                at);
        return replica;
    }

    @SuppressWarnings("unchecked")
    private ReplicaDeployment select(List<ReplicaDeployment> replicas) {
        TypedQuery<ReplicaDeployment> query = mock(TypedQuery.class);
        when(em.createQuery(anyString(), eq(ReplicaDeployment.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getResultList()).thenReturn(replicas);
        var cluster = mock(DatabaseCluster.class);
        when(cluster.getId()).thenReturn("cluster");
        var source = DatabaseInstance.managed("source", "host", "runtime", UUID);
        return ReflectionTestUtils.invokeMethod(
                transitions, "selectBestEffortCandidate", cluster, source);
    }
}
