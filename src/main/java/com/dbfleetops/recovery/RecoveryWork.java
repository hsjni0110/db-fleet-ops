package com.dbfleetops.recovery;
import jakarta.persistence.*;
import lombok.Getter;
@Entity @Getter
public class RecoveryWork {
    @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
    @Version private long version;
    private Long databaseId;
    private Long agentId;
    private Long runId;
    @Column(unique=true) private Long jobId;
    private String action;
    private String status="PENDING";
    private String token;
    @Lob @Column(columnDefinition="LONGTEXT") private String requestJson;
    @Lob @Column(columnDefinition="LONGTEXT") private String resultJson;
    private String message;
    protected RecoveryWork() {}
    RecoveryWork(Long db,Long agent,Long run,String action,String request) {
        this.databaseId=db;this.agentId=agent;this.runId=run;this.action=action;this.requestJson=request;
    }
    void attach(Long job) { jobId=job; }
    void completed(String result) { resultJson=result; status="SUCCEEDED"; token=java.util.UUID.randomUUID().toString(); }
    void failed(String error) { status="FAILED";message=error; }
}
