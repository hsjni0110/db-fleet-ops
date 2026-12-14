package com.dbfleetops.replication;

import static org.assertj.core.api.Assertions.assertThat;

import com.dbfleetops.replication.domain.ReplicaReadPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

class ReplicaReadPolicyTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ReplicaReadPolicy policy = new ReplicaReadPolicy();
    private final Instant now = Instant.parse("2026-12-14T00:00:00Z");

    private ObjectNode valid() throws Exception {
        return (ObjectNode)
                json.readTree(
                        """
{"sourceUuid":"primary", "serverUuid":"replica", "executedGtid":"primary:1-100",
 "missingGtid":"", "errantGtid":"", "receiverRunning":true,
 "applierRunning":true, "readOnly":true, "superReadOnly":true,
 "autoPosition":true,"filtered":false,"lagSeconds":0,
 "receiverError":0,"applierError":0,"error":"",
 "observedAt":"2026-12-14T00:00:00Z"}
""");
    }

    @Test
    void candidateMustBeCaughtUpAndReadOnly() throws Exception {
        assertThat(policy.rejection(valid(), "primary", "replica", now)).isNull();
        for (String field :
                List.of(
                        "receiverRunning",
                        "applierRunning",
                        "readOnly",
                        "superReadOnly",
                        "autoPosition")) {
            var input = valid().put(field, false);
            assertThat(policy.rejection(input, "primary", "replica", now)).as(field).isNotNull();
        }
        for (String field : List.of("missingGtid", "errantGtid", "error")) {
            var input = valid().put(field, "incomplete");
            assertThat(policy.rejection(input, "primary", "replica", now)).as(field).isNotNull();
        }
        assertThat(policy.rejection(valid().put("filtered", true), "primary", "replica", now))
                .isNotNull();
        assertThat(
                        policy.rejection(
                                valid().put("observedAt", now.minusSeconds(16).toString()),
                                "primary",
                                "replica",
                                now))
                .isNotNull();
        assertThat(policy.rejection(valid(), "changed-source", "replica", now)).isNotNull();
        var missing = valid();
        missing.remove("missingGtid");
        assertThat(policy.rejection(missing, "primary", "replica", now)).isNotNull();
    }
}
