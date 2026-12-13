package com.dbfleetops.topology.application;
import com.dbfleetops.agent.infra.AgentRepository;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.infra.*;
import com.dbfleetops.topology.adapter.*;
import com.dbfleetops.topology.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import java.util.*;
import java.nio.charset.StandardCharsets;
@Service
@Transactional
public class TopologyService {
    private final AgentRepository agents;
    private final ManagedDatabaseRepository databases;
    private final DatabaseCredentialRepository credentials;
    private final CredentialCipher cipher;
    private final ManagedHostRepository hosts;
    private final DatabaseInstanceRepository instances;
    private final InstanceObservationRepository observations;
    private final ManagedVolumeRepository volumes;
    public TopologyService(AgentRepository agents, ManagedDatabaseRepository databases,
            DatabaseCredentialRepository credentials, CredentialCipher cipher,
            ManagedHostRepository hosts, DatabaseInstanceRepository instances,
            InstanceObservationRepository observations, ManagedVolumeRepository volumes) {
        this.agents = agents;
        this.databases = databases;
        this.credentials = credentials;
        this.cipher=cipher;
        this.hosts = hosts;
        this.instances = instances;
        this.observations = observations;
        this.volumes = volumes;
    }
    private void authenticate(Long agentId, String token) {
        if(token==null || !agents.findById(agentId).map(a->a.matchesToken(token)).orElse(false)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Agent 인증 실패");
    }
    public String bindHost(Long agentId, String token, String daemon) {
        authenticate(agentId, token);
        agents.findLockedById(agentId).orElseThrow();
        String identity=daemon==null||daemon.isBlank()?null:daemon.trim();
        if(identity!=null && identity.length()>200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "daemon 식별자 오류");
        var existing=hosts.findByAgentId(agentId);
        if(identity!=null) hosts.findByDaemonIdentity(identity).ifPresent(h-> {
            if(!h.getAgentId().equals(agentId)) throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 등록된 Docker daemon");
        });
        if(existing.isPresent()) {
            var h=existing.get();
            if(identity!=null && h.getDaemonIdentity()!=null && !h.getDaemonIdentity().equals(identity)) throw new ResponseStatusException(HttpStatus.CONFLICT, "호스트 daemon 변경 확인 필요");
            if(identity!=null) h.attachDaemon(identity);
            return h.getId();
        }
        return hosts.saveAndFlush(new ManagedHost(agentId, identity)).getId();
    }
    public static String targetVersion(ManagedDatabase db) {
        return UUID.nameUUIDFromBytes((db.getId()+"|"+db.getHost()+"|"+db.getPort()+"|"+db.getDatabaseName()+"|"+db.getAssignedAgentId()+"|"+db.getUpdatedAt()).getBytes(StandardCharsets.UTF_8)).toString();
    }
    public record Target(Long databaseId, String host, int port, String databaseName, String username, String password, String targetVersion) {
    }
    @Transactional(readOnly=true)
    public List<Target> targets(Long agentId, String token) {
        authenticate(agentId, token);
        return databases.findAll().stream().filter(d->Objects.equals(d.getAssignedAgentId(), agentId)&&d.getStatus()==DatabaseStatus.ACTIVE&&d.getEngine()==DatabaseEngine.MYSQL)
        .flatMap(d->credentials.findByDatabaseId(d.getId()).stream().map(c->new Target(d.getId(), d.getHost(), d.getPort(), d.getDatabaseName(), c.getUsername(), c.revealPassword(cipher), targetVersion(d)))).toList();
    }
    public void observe(Long agentId, String token, Long databaseId, String version, String uuid, String status, Instant at) {
        authenticate(agentId, token);
        var db=databases.findLockedById(databaseId).orElseThrow();
        if(!Objects.equals(db.getAssignedAgentId(), agentId)||db.getStatus()!=DatabaseStatus.ACTIVE) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "관측 담당 Agent 불일치");
        if(!targetVersion(db).equals(version)) throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 대상 변경");
        if(at==null||at.isBefore(Instant.now().minusSeconds(30))||at.isAfter(Instant.now().plusSeconds(2))) throw new ResponseStatusException(HttpStatus.CONFLICT, "관측 시각 만료");
        var previous=observations.findById(databaseId);
        if(previous.isPresent()&&!at.isAfter(previous.get().getObservedAt())) throw new ResponseStatusException(HttpStatus.CONFLICT, "이전 관측 보고");
        if(!Set.of("UP", "DOWN").contains(status==null?"":status)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "관측 상태 오류");
        var host=hosts.findByAgentId(agentId).orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT, "호스트 등록 필요"));
        String instanceId=db.getInstanceId();
        if("UP".equals(status)) {
            try {
                if(!UUID.fromString(uuid).toString().equalsIgnoreCase(uuid)) throw new IllegalArgumentException();
            }
            catch(Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "server UUID 오류");
            }
            if(db.getInstanceId()!=null) {
                var managed=instances.findById(db.getInstanceId()).orElse(null);
                if(managed!=null && "FLEETOPS_MANAGED".equals(managed.getOwnership()) && !uuid.equals(managed.getServerUuid()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"관리형 DB의 UUID가 변경되었습니다. 자원 확인이 필요합니다.");
            }
            var instance=instances.findByServerUuid(uuid).orElseGet(()->instances.saveAndFlush(DatabaseInstance.external(uuid)));
            instanceId=instance.getId();
            db.linkInstance(instanceId);
        }
        observations.save(new InstanceObservation(databaseId, instanceId, host.getId(), version, status, at));
    }
    public record RecoveryResource(String hostId, String instanceId, String volumeId, String runtimeId, String serverUuid, String state) {
        public RecoveryResource(String host,String instance,String volume,String runtime,String uuid) {this(host,instance,volume,runtime,uuid,"running");}
    }
    public void recordRecovery(Long agentId, String candidate, RecoveryResource r) {
        var host=hosts.findByAgentId(agentId).orElseThrow();
        if(!Objects.equals(candidate, r.instanceId())||!Objects.equals(candidate, r.volumeId())||!host.getId().equals(r.hostId())) throw new ResponseStatusException(HttpStatus.CONFLICT, "복구 자원 식별 불일치");
        var volume=new ManagedVolume(r.volumeId(),r.hostId(),candidate,"fleetops-volume-"+r.volumeId());
        if(!"running".equals(r.state()) || r.serverUuid()==null || r.serverUuid().isBlank()) volume.requireInspection();
        volumes.save(volume);
        if(r.serverUuid()==null||r.serverUuid().isBlank()) return;
        if(r.runtimeId()==null||r.runtimeId().isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT,"복구 runtime 식별 누락");
        try {
            UUID.fromString(r.serverUuid());
        }
        catch(Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "복구 UUID 오류");
        }
        var existing=instances.findById(candidate);
        if(existing.isPresent()) {
            var i=existing.get();
            if(!Objects.equals(i.getHostId(), r.hostId())||!Objects.equals(i.getRuntimeRef(), r.runtimeId())||!Objects.equals(i.getServerUuid(), r.serverUuid())) throw new ResponseStatusException(HttpStatus.CONFLICT, "복구 자원 변경");
            return;
        }
        instances.saveAndFlush(DatabaseInstance.recovery(candidate, r.hostId(), r.runtimeId(), r.serverUuid()));

    }
    public record View(String instanceId, String hostId, String observerHostId, String ownership, String serverUuid, String status, Instant observedAt) {
    }
    @Transactional(readOnly=true)
    public View view(Long databaseId) {
        var db=databases.findById(databaseId).orElseThrow();
        var observation=observations.findById(databaseId).orElse(null);
        var instance=db.getInstanceId()==null?null:instances.findById(db.getInstanceId()).orElse(null);
        boolean fresh=observation!=null&&observation.getTargetVersion().equals(targetVersion(db))&&observation.getObservedAt().isAfter(Instant.now().minusSeconds(15));
        return new View(instance==null?null:instance.getId(), instance==null?null:instance.getHostId(), observation==null?null:observation.getObserverHostId(), instance==null?"EXTERNAL":instance.getOwnership(), instance==null?null:instance.getServerUuid(), fresh?observation.getStatus():"UNKNOWN", observation==null?null:observation.getObservedAt());
    }
}
