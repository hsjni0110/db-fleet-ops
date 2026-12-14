package com.dbfleetops.backup.api;

import com.dbfleetops.backup.application.BackupPolicyService;
import com.dbfleetops.backup.domain.BackupPolicy;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/databases/{databaseId}/protection")
public class DataProtectionController {
    private final BackupPolicyService policies;
    private final com.dbfleetops.backup.application.ArtifactRetentionService retention;
    private final com.dbfleetops.backup.application.BackupArtifactService artifacts;
    public DataProtectionController(BackupPolicyService policies,com.dbfleetops.backup.application.BackupArtifactService artifacts,com.dbfleetops.backup.application.ArtifactRetentionService retention) {this.retention=retention;this.policies=policies;this.artifacts=artifacts;}
    public record RetireRequest(String requestId) {}
    @PostMapping("/artifacts/{id}/retire") public Object retire(@PathVariable Long databaseId,@PathVariable Long id,@RequestBody RetireRequest request){return retention.retire(databaseId,id,request.requestId());}
    @GetMapping("/artifacts") public Object artifacts(@PathVariable Long databaseId,@RequestParam(defaultValue="0") int offset) {return artifacts.list(databaseId,offset);}
    @PutMapping("/policy") public BackupPolicy configure(@PathVariable Long databaseId,@RequestBody BackupPolicyService.Input input) {return policies.configure(databaseId,input);}
    @GetMapping("/policy") public BackupPolicy policy(@PathVariable Long databaseId) {return policies.get(databaseId);}
}
