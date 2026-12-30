package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.ha.adapter.ReplicaLoadReader;
import com.dbfleetops.observability.domain.NodeTelemetrySnapshot;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

class ReplicaLoadReaderTest {
    private final EntityManager em = mock(EntityManager.class);
    private final ObjectMapper json = new ObjectMapper();
    private final ReplicaLoadReader reader = new ReplicaLoadReader(em, json);
    private final Instant now = Instant.parse("2026-12-30T00:00:00Z");

    private void observation(String id, int age, String runtime, Double cpu, int locks) {
        var node = json.createObjectNode();
        node.put("runtimeId", runtime);
        node.put("serverUuid", "uuid");
        node.put("error", "");
        node.put("cpuCapacityPercent", cpu);
        node.put("diskReadBytesPerSecond", 0);
        node.put("userSelectPerSecond", 100);
        node.put("activeQueries", 1);
        node.put("lockWaits", locks);
        node.put("hostCpuPercent", 20);
        node.put("hostMemoryAvailableBytes", 4L * 1024 * 1024 * 1024);
        var s = new NodeTelemetrySnapshot(id);
        s.update(now.minusSeconds(age), node.toString());
        when(em.find(NodeTelemetrySnapshot.class, id)).thenReturn(s);
        when(em.find(DatabaseInstance.class, id))
                .thenReturn(DatabaseInstance.managed(id, "host", "runtime", "uuid"));
    }

    @Test
    void allReadyReplicasMustHaveFreshMatchingMetrics() {
        observation("a", 2, "runtime", 80.0, 0);
        assertThat(reader.read(List.of("a", "b"), now, false).sample()).isNull();
        observation("b", 20, "runtime", 10.0, 0);
        assertThat(reader.read(List.of("a", "b"), now, false).sample()).isNull();
        observation("b", 2, "old-runtime", 10.0, 0);
        assertThat(reader.read(List.of("a", "b"), now, false).blockedReason()).contains("출처");
        observation("b", 2, "runtime", 10.0, 0);
        var sample = reader.read(List.of("a", "b"), now, false).sample();
        assertThat(sample.averageCpuPercent()).isEqualTo(45);
        assertThat(sample.selectPerSecond()).isEqualTo(200);
    }

    @Test
    void nullMetricsAndLocksAreNotZeroLoad() {
        observation("a", 2, "runtime", null, 0);
        assertThat(reader.read(List.of("a"), now, false).blockedReason()).contains("미수집");
        observation("a", 2, "runtime", 80.0, 1);
        assertThat(reader.read(List.of("a"), now, false).blockedReason()).contains("잠금");
    }
}
