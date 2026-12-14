package com.dbfleetops.backup.application;

import com.dbfleetops.backup.domain.*;
import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.domain.*;
import com.dbfleetops.operation.task.domain.OperationTask;
import com.dbfleetops.topology.domain.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;
import java.util.*;

@Service @Transactional
public class BackupArtifactService {
    private final EntityManager em;
    private final ObjectMapper json;
    private final CredentialCipher cipher;
    public BackupArtifactService(EntityManager em,ObjectMapper json,CredentialCipher cipher) {this.em=em;this.json=json;this.cipher=cipher;}
    private JsonNode read(String value) {try{return json.readTree(value);}catch(Exception e){throw conflict("백업 근거 JSON 오류");}}
    private ResponseStatusException conflict(String reason) {return new ResponseStatusException(HttpStatus.CONFLICT,reason);}
    private BackupArtifact locked(Long id) {
        var a=em.find(BackupArtifact.class,id,LockModeType.PESSIMISTIC_WRITE);
        if(a==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"백업 산출물이 없습니다.");return a;
    }
    public void recordVerified(Long backupTaskId,Long verificationTaskId,String verificationJson) {
        if(em.find(BackupArtifact.class,backupTaskId)!=null) return;
        var task=em.find(OperationTask.class,backupTaskId);var verify=em.find(OperationTask.class,verificationTaskId);
        if(task==null||verify==null) throw conflict("백업 Task 근거가 없습니다.");
        var input=read(task.getParametersJson());var result=read(task.getResultPayloadJson());var checked=read(verificationJson);
        Long databaseId=input.path("databaseId").asLong();
        var host=em.createQuery("select h from ManagedHost h where h.agentId=:agent",ManagedHost.class).setParameter("agent",task.getAgentId()).getResultStream().findFirst();
        var backup=json.createObjectNode().put("artifactId",backupTaskId).put("jobId",task.getOperationJobId()).put("taskId",backupTaskId)
            .put("file",result.path("backupFile").asText()).put("checksum",result.path("checksumSha256").asText())
            .put("createdAt",result.path("createdAt").asText()).put("sourceServerUuid",result.path("sourceServerUuid").asText())
            .put("serverVersion",result.path("serverVersion").asText());
        backup.set("position",result.path("binlogPosition"));
        var tables=backup.putObject("tables");for(var item:checked.path("items")) if(item.hasNonNull("rowCount")) tables.put(item.path("tableName").asText(),item.path("rowCount").asLong());
        backup.set("rules",read(verify.getParametersJson()).path("businessRules").isArray()?read(verify.getParametersJson()).path("businessRules"):json.createArrayNode());
        boolean bound=result.path("sourceBound").asBoolean() && "SCHEMA".equals(result.path("scope").asText())
            && input.path("expectedServerUuid").asText().equals(result.path("sourceServerUuid").asText())
            && read(verify.getParametersJson()).path("isolated").asBoolean() && "REMOVED".equals(checked.path("resource").path("state").asText())
            && !tables.isEmpty() && result.path("binlogPosition").path("position").asLong()>=4
            && host.isPresent() && task.getExpectedInstanceId()!=null;
        Instant created;
        try {created=Instant.parse(result.path("createdAt").asText());} catch(Exception invalid) {created=Instant.now();bound=false;}
        em.persist(new BackupArtifact(backupTaskId,databaseId,task.getAgentId(),host.map(ManagedHost::getId).orElse(null),task.getExpectedInstanceId(),
            result.path("backupFile").asText(),result.path("checksumSha256").asText(),result.path("sourceServerUuid").asText(),result.path("serverVersion").asText(),bound,backup.toString(),created));
    }
    public record ArtifactView(Long id,Long databaseId,String sourceInstanceId,String sourceUuid,String hostId,String scope,String version,String state,
        String archiveId,String confirmedAt,String receivedFile,long receivedPosition,String confirmedFile,long confirmedPosition,Instant checkedAt,boolean pinned,boolean deletionCandidate,String reason,List<String> referenceOwners,Long retireJobId,Instant createdAt) {}
    @Transactional(readOnly=true)
    public List<ArtifactView> list(Long databaseId) {return list(databaseId,0);}
    @Transactional(readOnly=true)
    public List<ArtifactView> list(Long databaseId,int offset) {
        if(offset<0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"조회 위치는 0 이상이어야 합니다.");
        var policy=em.find(BackupPolicy.class,databaseId);
        return em.createQuery("select a from BackupArtifact a where a.databaseId=:db order by a.createdAt desc,a.id desc",BackupArtifact.class).setParameter("db",databaseId).setFirstResult(offset).setMaxResults(100).getResultList().stream().map(a->{
            boolean pinned=hasReferences(a.getId());boolean expired=policy!=null&&a.getCreatedAt().plusSeconds(policy.getRetentionDays()*86400L).isBefore(Instant.now());
            String state=a.getState();if("AVAILABLE".equals(state)&&(a.getCheckedAt()==null||a.getCheckedAt().isBefore(Instant.now().minusSeconds(60)))) state="UNKNOWN";
            return new ArtifactView(a.getId(),a.getDatabaseId(),a.getSourceInstanceId(),a.getSourceUuid(),a.getHostId(),a.getScope(),a.getServerVersion(),state,a.getArchiveId(),a.getConfirmedAt(),a.getReceivedFile(),a.getReceivedPosition(),a.getConfirmedFile(),a.getConfirmedPosition(),a.getCheckedAt(),pinned,expired&&!pinned&&!Set.of("DELETED","DELETING","UNKNOWN").contains(a.getState()),a.getReason(),em.createQuery("select r.owner from ArtifactReference r where r.artifactId=:id",String.class).setParameter("id",a.getId()).getResultList(),a.getRetireJobId(),a.getCreatedAt());
        }).toList();
    }
    private void authenticate(Long agentId,String token) {
        var agent=em.find(com.dbfleetops.agent.domain.Agent.class,agentId);
        if(token==null||agent==null||agent.getStatus()==com.dbfleetops.agent.domain.AgentStatus.DISABLED||!agent.matchesToken(token)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Agent 인증 실패");
    }
    public List<ObjectNode> targets(Long agentId,String token) {
        authenticate(agentId,token);
        var out=new ArrayList<ObjectNode>();
        var newest=new HashSet<Long>();var available=new HashSet<Long>();
        for(var a:em.createQuery("""
            select a from BackupArtifact a where a.agentId=:agent and a.state in ('VALIDATED','AVAILABLE','INVALID')
            and (not exists (select newer.id from BackupArtifact newer where newer.databaseId=a.databaseId and newer.agentId=a.agentId
                and newer.state in ('VALIDATED','AVAILABLE','INVALID') and (newer.createdAt>a.createdAt or (newer.createdAt=a.createdAt and newer.id>a.id)))
              or (a.state='AVAILABLE' and not exists (select usable.id from BackupArtifact usable where usable.databaseId=a.databaseId and usable.agentId=a.agentId
                and usable.state='AVAILABLE' and (usable.createdAt>a.createdAt or (usable.createdAt=a.createdAt and usable.id>a.id)))))
            order by a.createdAt desc,a.id desc
            """,BackupArtifact.class).setParameter("agent",agentId).getResultList()) {
            var db=em.find(ManagedDatabase.class,a.getDatabaseId());var policy=em.find(BackupPolicy.class,a.getDatabaseId());
            if(policy==null||!policy.isEnabled()||db==null||db.getStatus()!=DatabaseStatus.ACTIVE||!Objects.equals(db.getAssignedAgentId(),agentId)||!Objects.equals(db.getInstanceId(),a.getSourceInstanceId())) continue;
            // 새 기준점이 확정되면 이전 아카이브는 고정해 반복 수집·저장 증가를 제한한다.
            boolean first=newest.add(a.getDatabaseId());
            boolean usable="AVAILABLE".equals(a.getState()) && available.add(a.getDatabaseId());
            if(!first && !usable) continue;
            var credential=em.createQuery("select c from DatabaseCredential c where c.databaseId=:db",DatabaseCredential.class).setParameter("db",db.getId()).getSingleResult();
            var target=json.createObjectNode().put("databaseId",db.getId()).put("databaseName",db.getName()).put("schema",db.getDatabaseName()).put("host",db.getHost()).put("port",db.getPort())
                .put("username",credential.getUsername()).put("password",cipher.decrypt(credential.getEncryptedPassword()));
            target.set("backup",read(a.getBackupJson()));out.add(target);
        }
        return out;
    }
    public void report(Long agentId,String token,Long artifactId,JsonNode report) {
        authenticate(agentId,token);var a=locked(artifactId);
        if(!Objects.equals(a.getAgentId(),agentId)||Set.of("DELETING","DELETED","UNKNOWN").contains(a.getState())) throw conflict("수집 대상 또는 상태 변경");
        if(report.hasNonNull("error")) {a.invalid("수집 실패 · 원본·저장소·로그 공백 확인 필요",Instant.now());return;}
        String archive=report.path("archiveId").asText();String uuid=report.path("serverUuid").asText();String at=report.path("confirmedAt").asText();
        if(!archive.matches("archive-[0-9]+")||!Objects.equals(uuid,a.getSourceUuid())||!report.path("logs").isArray()||report.path("logs").isEmpty()) throw conflict("수집 근거 식별 불일치");
        validateBoundary(a,report);
        for(var log:report.path("logs")) {
            String file=log.path("name").asText(),checksum=log.path("checksum").asText();long start=log.path("start").asLong(),end=log.path("end").asLong();
            if(!file.matches("[A-Za-z0-9_-]+\\.[0-9]+")||!checksum.matches("[a-f0-9]{64}")||start<4||end<start) throw conflict("수집 구간 형식 오류");
            var segment=new BinlogSegment(a.getId(),archive,uuid,file,start,end,checksum);var old=em.find(BinlogSegment.class,segment.getId());
            if(old==null) em.persist(segment);
            else if(!old.getChecksum().equals(checksum)||old.getStartPosition()!=start||old.getEndPosition()!=end) throw conflict("불변 구간 변경 거부");
        }
        a.collected(archive,at,report.path("received").path("file").asText(),report.path("received").path("position").asLong(),report.path("confirmed").path("file").asText(),report.path("confirmed").path("position").asLong(),Instant.now());
        if(report.hasNonNull("warning")) a.warning("신규 수집 중단 · 이전 확정 구간만 사용 가능");
    }
    private void validateBoundary(BackupArtifact a,JsonNode report) {
        var logs=report.path("logs");var first=logs.get(0);var last=logs.get(logs.size()-1);
        var base=read(a.getBackupJson()).path("position");var confirmed=report.path("confirmed");var received=report.path("received");
        try {
            if(!first.path("name").asText().equals(base.path("file").asText())||first.path("start").asLong()!=base.path("position").asLong()
                ||!last.path("name").asText().equals(confirmed.path("file").asText())||last.path("end").asLong()!=confirmed.path("position").asLong()
                ||comparePosition(received.path("file").asText(),received.path("position").asLong(),confirmed.path("file").asText(),confirmed.path("position").asLong())<0)
                throw conflict("수신·확정 범위 근거 불일치");
            if(a.getConfirmedFile()!=null && (comparePosition(confirmed.path("file").asText(),confirmed.path("position").asLong(),a.getConfirmedFile(),a.getConfirmedPosition())<0
                ||Instant.parse(report.path("confirmedAt").asText()).isBefore(Instant.parse(a.getConfirmedAt())))) throw conflict("이전 확정 범위로 되돌릴 수 없습니다.");
            Instant.parse(report.path("confirmedAt").asText());
            for(int i=1;i<logs.size();i++) {
                String before=logs.get(i-1).path("name").asText(),next=logs.get(i).path("name").asText();
                int dot=before.lastIndexOf('.');
                if(dot<0||!next.startsWith(before.substring(0,dot+1))||Long.parseLong(next.substring(dot+1))!=Long.parseLong(before.substring(dot+1))+1||logs.get(i).path("start").asLong()!=4)
                    throw conflict("확정 파일 연결 공백");
            }
        } catch(ResponseStatusException e){throw e;} catch(Exception e){throw conflict("확정 범위 형식 오류");}
    }
    private int comparePosition(String file,long position,String previous,long previousPosition) {
        if(position<4||previousPosition<4||!file.matches("[A-Za-z0-9_-]+\\.[0-9]+")||!previous.matches("[A-Za-z0-9_-]+\\.[0-9]+"))throw conflict("확정 좌표 형식 오류");
        int dot=file.lastIndexOf('.');if(!previous.startsWith(file.substring(0,dot+1)))throw conflict("확정 파일 출처 변경");
        int order=Long.compare(Long.parseLong(file.substring(dot+1)),Long.parseLong(previous.substring(dot+1)));
        return order==0?Long.compare(position,previousPosition):order;
    }
    public boolean hasReferences(Long id) {return em.createQuery("select count(r) from ArtifactReference r where r.artifactId=:id",Long.class).setParameter("id",id).getSingleResult()>0;}
    public void pin(Long id,String owner) {
        var a=locked(id);if(!"AVAILABLE".equals(a.getState())) throw conflict("사용 가능한 확정 산출물이 아닙니다.");
        var ref=new ArtifactReference(id,owner);if(em.find(ArtifactReference.class,ref.getId())==null) em.persist(ref);
    }
    public void release(Long id,String owner) {locked(id);var ref=em.find(ArtifactReference.class,id+":"+owner);if(ref!=null) em.remove(ref);}
    public ObjectNode recoveryBackup(Long databaseId,Long agentId,Instant at) {
        try(var candidates=em.createQuery("select a from BackupArtifact a where a.databaseId=:db and a.agentId=:agent and a.state='AVAILABLE' and a.createdAt<=:at order by a.createdAt desc",BackupArtifact.class).setParameter("db",databaseId).setParameter("agent",agentId).setParameter("at",at).getResultStream()) {
            return candidates.filter(a->!Instant.parse(a.getConfirmedAt()).isBefore(at)).findFirst().map(this::backupView).orElse(null);
        }
    }
    public ObjectNode recoveryBackup(Long databaseId,Long agentId) {
        var candidates=em.createQuery("select a from BackupArtifact a where a.databaseId=:db and a.agentId=:agent and a.state='AVAILABLE' order by a.createdAt desc",BackupArtifact.class).setParameter("db",databaseId).setParameter("agent",agentId).setMaxResults(1).getResultList();
        if(candidates.isEmpty()) return null;
        return backupView(candidates.getFirst());
    }
    private ObjectNode backupView(BackupArtifact a) {var backup=(ObjectNode)read(a.getBackupJson());backup.put("collectedArchiveId",a.getArchiveId());return backup;}
}
