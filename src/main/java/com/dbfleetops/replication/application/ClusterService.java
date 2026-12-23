package com.dbfleetops.replication.application;

import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.dbfleetops.topology.domain.ManagedHost;
import com.dbfleetops.topology.domain.ProvisioningCredential;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@Transactional
public class ClusterService {
    private final EntityManager em;

    public ClusterService(EntityManager em) {
        this.em = em;
    }

    public record Create(
            String requestId,
            String primaryInstanceId,
            String readCredentialRef,
            int minimumReplicas,
            int maximumReplicas) {}

    public record View(
            String clusterId,
            Long primaryDatabaseId,
            String primaryInstanceId,
            String hostId,
            int minimumReplicas,
            int maximumReplicas,
            int targetReplicas,
            long topologyVersion,
            Integer writePort,
            Integer readPort,
            String readUsername,
            String limitation) {}

    public View create(Create request) {
        requireUuid(request.requestId());
        var primary =
                request.primaryInstanceId() == null
                        ? null
                        : em.find(
                                InstanceDeployment.class,
                                request.primaryInstanceId(),
                                LockModeType.PESSIMISTIC_WRITE);
        var instance = primary == null ? null : em.find(DatabaseInstance.class, primary.getId());
        if (primary == null
                || instance == null
                || !"AVAILABLE".equals(primary.getState())
                || !"FLEETOPS_MANAGED".equals(instance.getOwnership())) {
            throw conflict("검증된 관리형 Primary가 필요합니다.");
        }
        if (request.minimumReplicas() < 1
                || request.maximumReplicas() > 4
                || request.minimumReplicas() > request.maximumReplicas()) {
            throw bad("Replica 정책은 최소 1개 이상, 최대 4개 이내여야 합니다.");
        }
        var host = em.find(ManagedHost.class, primary.getHostId(), LockModeType.PESSIMISTIC_WRITE);
        var database = em.find(ManagedDatabase.class, primary.getDatabaseId());
        if (!Objects.equals(database.getInstanceId(), primary.getId())
                || !Objects.equals(database.getAssignedAgentId(), host.getAgentId())) {
            throw conflict("Primary의 호스트 연결이 변경되었습니다.");
        }
        var existing = em.find(DatabaseCluster.class, request.requestId());
        if (existing != null) {
            if (!existing.getPrimaryInstanceId().equals(primary.getId())
                    || !Objects.equals(existing.getReadCredentialRef(), request.readCredentialRef())
                    || existing.getMinimumReplicas() != request.minimumReplicas()
                    || existing.getMaximumReplicas() != request.maximumReplicas()) {
                throw conflict("같은 요청 ID에 다른 클러스터 설정을 사용할 수 없습니다.");
            }
            return view(existing);
        }
        var read =
                request.readCredentialRef() == null
                        ? null
                        : em.find(ProvisioningCredential.class, request.readCredentialRef());
        var write = em.find(ProvisioningCredential.class, primary.getCredentialRef());
        if (read == null || read.getUsername().equals(write.getUsername())) {
            throw bad("쓰기 서비스 계정과 다른 읽기 전용 계정 참조가 필요합니다.");
        }
        if (!em.createQuery(
                        "select c from DatabaseCluster c where c.primaryInstanceId=:id",
                        DatabaseCluster.class)
                .setParameter("id", primary.getId())
                .getResultList()
                .isEmpty()) {
            throw conflict("이미 클러스터에 연결된 Primary입니다.");
        }
        var cluster =
                new DatabaseCluster(
                        request.requestId(),
                        primary,
                        request.readCredentialRef(),
                        request.minimumReplicas(),
                        request.maximumReplicas());
        em.persist(cluster);
        return view(cluster);
    }

    @Transactional(readOnly = true)
    public List<View> list() {
        return em
                .createQuery("select c from DatabaseCluster c", DatabaseCluster.class)
                .getResultList()
                .stream()
                .map(this::view)
                .toList();
    }

    public DatabaseCluster require(String id) {
        var cluster = em.find(DatabaseCluster.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (cluster == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "클러스터가 없습니다.");
        }
        return cluster;
    }

    public View get(String id) {
        return view(require(id));
    }

    private View view(DatabaseCluster cluster) {
        var read = em.find(ProvisioningCredential.class, cluster.getReadCredentialRef());
        return new View(
                cluster.getId(),
                cluster.getPrimaryDatabaseId(),
                cluster.getPrimaryInstanceId(),
                cluster.getHostId(),
                cluster.getMinimumReplicas(),
                cluster.getMaximumReplicas(),
                cluster.getTargetReplicas(),
                cluster.getTopologyVersion(),
                cluster.getWritePort(),
                cluster.getReadPort(),
                read.getUsername(),
                "관측이 15초 이상 갱신되지 않거나 Controller 상태 확인이 실패하면 분산 읽기를 차단합니다. 최신 읽기는 Primary 접속점을"
                        + " 사용하세요.");
    }

    static void requireUuid(String id) {
        try {
            if (!UUID.fromString(id).toString().equals(id)) {
                throw new IllegalArgumentException();
            }
        } catch (Exception invalid) {
            throw bad("요청 ID는 표준 UUID여야 합니다.");
        }
    }

    static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
