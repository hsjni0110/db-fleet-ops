package com.dbfleetops.topology.application.required;

import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceObservation;
import com.dbfleetops.topology.domain.ManagedHost;
import com.dbfleetops.topology.domain.ManagedVolume;

import java.util.Optional;

/** 호스트 식별, 실행 인스턴스, 관측과 복구 볼륨 기록을 제공하는 저장 경계입니다. 호출자의 트랜잭션에 참여합니다. */
public interface TopologyStore {
    /** Agent에 연결된 호스트를 조회하며 별도 쓰기 잠금은 획득하지 않습니다. */
    Optional<ManagedHost> findHostByAgentId(Long agentId);

    /** Docker daemon 식별자로 기존 호스트를 조회합니다. */
    Optional<ManagedHost> findHostByDaemonIdentity(String daemonIdentity);

    /** 호스트를 저장하고 즉시 동기화하여 중복 식별자 등의 저장 오류를 호출 시점에 전달합니다. */
    ManagedHost saveHostAndFlush(ManagedHost host);

    /** 인스턴스 식별자로 실행 자원을 조회합니다. */
    Optional<DatabaseInstance> findInstanceById(String instanceId);

    /** MySQL 서버 UUID로 이미 등록된 인스턴스를 조회합니다. */
    Optional<DatabaseInstance> findInstanceByServerUuid(String serverUuid);

    /** 인스턴스를 저장하고 즉시 동기화하여 식별자 충돌을 호출 시점에 전달합니다. */
    DatabaseInstance saveInstanceAndFlush(DatabaseInstance instance);

    /** DB별 마지막 관측을 조회합니다. 관측 갱신 순서의 잠금은 호출자가 담당합니다. */
    Optional<InstanceObservation> findObservationByDatabaseId(Long databaseId);

    /** 마지막 관측을 저장하며 즉시 동기화를 강제하지 않습니다. */
    void saveObservation(InstanceObservation observation);

    /** 복구 볼륨을 저장하며 즉시 동기화를 강제하거나 실제 볼륨을 삭제하지 않습니다. */
    void saveVolume(ManagedVolume volume);
}
