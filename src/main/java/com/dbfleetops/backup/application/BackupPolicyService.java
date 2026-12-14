package com.dbfleetops.backup.application;

import com.dbfleetops.backup.domain.BackupPolicy;
import com.dbfleetops.database.domain.ManagedDatabase;
import com.dbfleetops.operation.job.domain.*;
import jakarta.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.*;
import java.util.List;

@Service @Transactional
public class BackupPolicyService {
    private final EntityManager em;
    private final Clock clock;
    public BackupPolicyService(EntityManager em,Clock clock) {this.em=em;this.clock=clock;}
    public record Input(boolean enabled,long intervalSeconds,int retentionDays) {}
    public BackupPolicy configure(Long databaseId,Input input) {
        if(input.intervalSeconds()<60 || input.intervalSeconds()>31536000 || input.retentionDays()<1 || input.retentionDays()>3650)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"백업 주기는 60초~1년, 보존 기간은 1~3650일이어야 합니다.");
        var db=em.find(ManagedDatabase.class,databaseId,LockModeType.PESSIMISTIC_WRITE);
        if(db==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"DB가 없습니다.");
        db.requireActive();
        var policy=em.find(BackupPolicy.class,databaseId,LockModeType.PESSIMISTIC_WRITE);
        if(policy==null) {policy=new BackupPolicy(databaseId);em.persist(policy);}
        policy.configure(input.enabled(),input.intervalSeconds(),input.retentionDays(),clock.instant());
        return policy;
    }
    @Transactional(readOnly=true)
    public BackupPolicy get(Long databaseId) {return em.find(BackupPolicy.class,databaseId);}
    @Transactional(readOnly=true)
    public List<Long> due() {
        return em.createQuery("select p.databaseId from BackupPolicy p where p.enabled=true and p.nextDueAt<=:now",Long.class)
            .setParameter("now",clock.instant()).setMaxResults(100).getResultList();
    }
    public Long tick(Long databaseId) {
        var db=em.find(ManagedDatabase.class,databaseId,LockModeType.PESSIMISTIC_WRITE);
        var policy=em.find(BackupPolicy.class,databaseId,LockModeType.PESSIMISTIC_WRITE);
        if(policy==null || !policy.isEnabled() || policy.getNextDueAt().isAfter(clock.instant())) return null;
        if(db==null || db.getStatus()!=com.dbfleetops.database.domain.DatabaseStatus.ACTIVE) return null;
        if(policy.getLastJobId()!=null) {
            var previous=em.find(OperationJob.class,policy.getLastJobId());
            if(previous!=null && List.of(JobStatus.QUEUED,JobStatus.RUNNING).contains(previous.getStatus())) return previous.getId();
        }
        String key="policy-"+databaseId+"-"+policy.getNextDueAt();
        var existing=em.createQuery("select j from OperationJob j where j.targetDatabaseId=:db and j.jobType=:type and j.idempotencyKey=:key",OperationJob.class)
            .setParameter("db",databaseId).setParameter("type",JobType.BACKUP).setParameter("key",key).getResultList();
        OperationJob job;
        if(existing.isEmpty()) {
            job=OperationJob.create(JobType.BACKUP,databaseId,"backup-policy",key,"{\"protection\":true}",LocalDateTime.now(clock));
            em.persist(job);em.flush();
        } else job=existing.getFirst();
        policy.scheduled(job.getId(),clock.instant());
        return job.getId();
    }
}
