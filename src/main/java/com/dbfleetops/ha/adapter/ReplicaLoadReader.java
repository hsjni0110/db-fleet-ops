package com.dbfleetops.ha.adapter;

import com.dbfleetops.ha.application.required.ReplicaLoadObservations;
import com.dbfleetops.ha.domain.ReadScalePolicy;
import com.dbfleetops.observability.domain.NodeTelemetrySnapshot;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 현재 읽기 Replica의 인증된 Agent 관측만 정책 입력으로 변환한다. */
@Component
public class ReplicaLoadReader implements ReplicaLoadObservations {
    private static final double MIB = 1024 * 1024;
    private final EntityManager em;
    private final ObjectMapper json;

    public ReplicaLoadReader(EntityManager em, ObjectMapper json) {
        this.em = em;
        this.json = json;
    }

    public Result read(List<String> ids, Instant now, boolean requireDisk) {
        if (ids.isEmpty()) return blocked("읽기 가능한 Replica가 없습니다.");
        Instant end = now;
        double cpuTotal = 0, cpuMax = 0, selects = 0, active = 0, hostCpu = 0;
        Double readMax = 0.0;
        double available = Double.MAX_VALUE;
        for (String id : ids) {
            var snapshot = em.find(NodeTelemetrySnapshot.class, id);
            var instance = em.find(DatabaseInstance.class, id);
            if (snapshot == null
                    || instance == null
                    || snapshot.getObservedAt() == null
                    || snapshot.getObservedAt().isBefore(now.minus(ReadScalePolicy.FRESHNESS)))
                return blocked("Replica Agent 관측 누락 또는 만료");
            try {
                JsonNode node = json.readTree(snapshot.getObservationJson());
                if (!Objects.equals(instance.getRuntimeRef(), node.path("runtimeId").asText())
                        || !Objects.equals(
                                instance.getServerUuid(), node.path("serverUuid").asText()))
                    return blocked("Replica 관측 출처가 현재 인스턴스와 다릅니다.");
                if (!node.path("error").asText("").isBlank())
                    return blocked(node.path("error").asText());
                double cpu = metric(node, "cpuCapacityPercent");
                cpuTotal += cpu;
                cpuMax = Math.max(cpuMax, cpu);
                double disk =
                        node.path("diskReadBytesPerSecond").isNumber()
                                ? metric(node, "diskReadBytesPerSecond") / MIB
                                : -1;
                if (disk < 0 && requireDisk) return blocked("Disk Read 관측이 없습니다.");
                // Disk 관측이 없으면 null을 보존한다. 사용 여부에 따른 판단은 정책이 담당한다.
                readMax = disk < 0 || readMax == null ? null : Math.max(readMax, disk);
                selects += metric(node, "userSelectPerSecond");
                active += metric(node, "activeQueries");
                if (metric(node, "lockWaits") > 0) return blocked("잠금 대기가 있어 자원 증설 판단을 보류합니다.");
                hostCpu = Math.max(hostCpu, metric(node, "hostCpuPercent"));
                available = Math.min(available, metric(node, "hostMemoryAvailableBytes"));
                if (snapshot.getObservedAt().isBefore(end)) end = snapshot.getObservedAt();
            } catch (Exception invalid) {
                return blocked("Replica 관측 지표 미수집: " + invalid.getMessage());
            }
        }
        return new Result(
                new ReadScalePolicy.Sample(
                        end,
                        cpuTotal / ids.size(),
                        cpuMax,
                        readMax,
                        selects,
                        active,
                        hostCpu,
                        available),
                null);
    }

    private double metric(JsonNode node, String name) {
        var value = node.path(name);
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0)
            throw new IllegalArgumentException(name);
        return value.asDouble();
    }

    private Result blocked(String reason) {
        return new Result(null, reason);
    }
}
