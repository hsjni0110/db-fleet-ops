package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.replication.domain.ReplicaDeployment;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

class BestEffortCandidateTest {
    private static final String UUID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private final ObjectMapper json = new ObjectMapper();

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

    private ReplicaDeployment select(List<ReplicaDeployment> replicas) {
        var result =
                new com.dbfleetops.ha.application.FailoverCandidateSelector(json)
                        .bestEffort(replicas, UUID, Instant.now());
        if (result.rejection() != null) throw new IllegalArgumentException(result.rejection());
        return result.selected();
    }

    @Test
    void recordsEveryCandidateAndPairwiseComparison() throws Exception {
        var first = candidate("1-5", "", Instant.now());
        var second = candidate("1-3", "4-8", Instant.now());
        var result =
                new com.dbfleetops.ha.application.FailoverCandidateSelector(json)
                        .bestEffort(List.of(first, second), UUID, Instant.now());
        assertThat(result.selected()).isSameAs(second);
        assertThat(result.decisions())
                .filteredOn(d -> d.phase().equals("CANDIDATE_CHECK"))
                .hasSize(2);
        assertThat(result.decisions())
                .filteredOn(d -> d.phase().equals("CANDIDATE_GTID_COMPARE"))
                .hasSize(2);
        assertThat(result.decisions().getLast().instanceId()).isEqualTo(second.getId());
        assertThat(result.decisions().getLast().phase()).isEqualTo("CANDIDATE_SELECTED");
    }

    @Test
    void staleCandidateIsRecordedAndNoCandidateIsSelected() throws Exception {
        var stale = candidate("1-5", "", Instant.now().minusSeconds(20));
        var result =
                new com.dbfleetops.ha.application.FailoverCandidateSelector(json)
                        .bestEffort(List.of(stale), UUID, Instant.now());
        assertThat(result.selected()).isNull();
        assertThat(result.decisions().getFirst().reason()).contains("관측 만료");
        assertThat(result.decisions().getLast().phase()).isEqualTo("ELECTION_BLOCKED");
    }
}
