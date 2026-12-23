package com.dbfleetops.topology.adapter.integration;

import com.dbfleetops.topology.adapter.DatabaseInstanceRepository;
import com.dbfleetops.topology.adapter.InstanceObservationRepository;
import com.dbfleetops.topology.adapter.ManagedHostRepository;
import com.dbfleetops.topology.adapter.ManagedVolumeRepository;
import com.dbfleetops.topology.application.required.TopologyStore;
import com.dbfleetops.topology.domain.DatabaseInstance;
import com.dbfleetops.topology.domain.InstanceObservation;
import com.dbfleetops.topology.domain.ManagedHost;
import com.dbfleetops.topology.domain.ManagedVolume;

import org.springframework.stereotype.Component;

import java.util.Optional;

/** 토폴로지 저장 계약을 기존 저장소에 연결하고 각 연산의 동기화 시점을 보존합니다. */
@Component
public class RepositoryTopologyStore implements TopologyStore {
    private final ManagedHostRepository hosts;
    private final DatabaseInstanceRepository instances;
    private final InstanceObservationRepository observations;
    private final ManagedVolumeRepository volumes;

    public RepositoryTopologyStore(
            ManagedHostRepository hosts,
            DatabaseInstanceRepository instances,
            InstanceObservationRepository observations,
            ManagedVolumeRepository volumes) {
        this.hosts = hosts;
        this.instances = instances;
        this.observations = observations;
        this.volumes = volumes;
    }

    @Override
    public Optional<ManagedHost> findHostByAgentId(Long agentId) {
        return hosts.findByAgentId(agentId);
    }

    @Override
    public Optional<ManagedHost> findHostByDaemonIdentity(String daemonIdentity) {
        return hosts.findByDaemonIdentity(daemonIdentity);
    }

    @Override
    public ManagedHost saveHostAndFlush(ManagedHost host) {
        return hosts.saveAndFlush(host);
    }

    @Override
    public Optional<DatabaseInstance> findInstanceById(String instanceId) {
        return instances.findById(instanceId);
    }

    @Override
    public Optional<DatabaseInstance> findInstanceByServerUuid(String serverUuid) {
        return instances.findByServerUuid(serverUuid);
    }

    @Override
    public DatabaseInstance saveInstanceAndFlush(DatabaseInstance instance) {
        return instances.saveAndFlush(instance);
    }

    @Override
    public Optional<InstanceObservation> findObservationByDatabaseId(Long databaseId) {
        return observations.findById(databaseId);
    }

    @Override
    public void saveObservation(InstanceObservation observation) {
        observations.save(observation);
    }

    @Override
    public void saveVolume(ManagedVolume volume) {
        volumes.save(volume);
    }
}
