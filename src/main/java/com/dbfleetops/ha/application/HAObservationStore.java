package com.dbfleetops.ha.application;

import com.dbfleetops.ha.domain.*;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.time.Instant;
import java.util.*;

/** 검증된 경로 관측을 공유한다. SQL 연결과 Agent 인증은 관측 서비스가 담당한다. */
@Service
public class HAObservationStore {
    private final EntityManager em;
    private final ObjectMapper json;

    public HAObservationStore(EntityManager em, ObjectMapper json) {
        this.em = em;
        this.json = json;
    }

    /** 대상 변경과 저장을 직렬화하며 늦게 끝난 이전 관측이 최신 기록을 덮어쓰지 못하게 한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(
            HAObservationService.Target target,
            ObservationWindow.Path path,
            ObservationWindow.PathState state,
            Instant capturedAt) {
        var cluster =
                em.find(DatabaseCluster.class, target.clusterId(), LockModeType.PESSIMISTIC_WRITE);
        var instance = em.find(DatabaseInstance.class, target.instanceId());
        var configuration = em.find(HAConfiguration.class, target.clusterId());
        if (cluster == null
                || instance == null
                || configuration == null
                || !Objects.equals(cluster.getPrimaryInstanceId(), target.instanceId())
                || cluster.getTopologyVersion() != target.topologyVersion()
                || configuration.policy().version() != target.policy().version()
                || !Objects.equals(instance.getServerUuid(), target.serverUuid())
                || !Objects.equals(instance.getRuntimeRef(), target.runtimeId())) return;
        String id = target.clusterId() + ":" + path;
        var row = em.find(HAPathObservation.class, id);
        if (row != null && !capturedAt.isAfter(row.getCapturedAt())) return;
        if (row == null) {
            row = new HAPathObservation(id);
            em.persist(row);
        }
        try {
            row.replace(
                    target.instanceId(),
                    target.serverUuid(),
                    target.runtimeId(),
                    target.topologyVersion(),
                    target.policy().version(),
                    capturedAt,
                    json.writeValueAsString(state));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("HA 관측 저장 실패", error);
        }
    }

    /** 조회 시점에 만료·미래 시각·Primary·실행 컨테이너·정책 버전을 다시 검증한다. */
    public Map<ObservationWindow.Path, ObservationWindow.PathState> read(
            DatabaseCluster cluster, HAPolicy policy, Instant now) {
        var result =
                new EnumMap<ObservationWindow.Path, ObservationWindow.PathState>(
                        ObservationWindow.Path.class);
        var instance = em.find(DatabaseInstance.class, cluster.getPrimaryInstanceId());
        if (instance == null) return result;
        for (var path : ObservationWindow.Path.values()) {
            var row = em.find(HAPathObservation.class, cluster.getId() + ":" + path);
            if (row == null
                    || row.getCapturedAt().isAfter(now)
                    || row.getPolicyVersion() != policy.version()
                    || row.getTopologyVersion() != cluster.getTopologyVersion()
                    || !Objects.equals(row.getInstanceId(), instance.getId())
                    || !Objects.equals(row.getServerUuid(), instance.getServerUuid())
                    || !Objects.equals(row.getRuntimeId(), instance.getRuntimeRef())) continue;
            try {
                var state = json.readValue(row.getPathJson(), ObservationWindow.PathState.class);
                if (state.observedAt() == null
                        || state.validUntil() == null
                        || state.observedAt().isAfter(now)
                        || !now.isBefore(state.validUntil())) continue;
                result.put(path, state);
            } catch (JsonProcessingException error) {
                /* 읽을 수 없는 관측은 정상으로 취급하지 않는다. */
            }
        }
        return Map.copyOf(result);
    }
}
