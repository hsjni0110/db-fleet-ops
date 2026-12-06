package com.dbfleetops.recovery;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@org.springframework.context.annotation.Profile("!worker")
@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/recoveries")
public class RecoveryController {
    @ExceptionHandler(IllegalStateException.class)
    public org.springframework.http.ProblemDetail conflict(IllegalStateException exception) {
        return org.springframework.http.ProblemDetail.forStatusAndDetail(org.springframework.http.HttpStatus.CONFLICT,exception.getMessage());
    }
    private final RecoveryService service;
    public RecoveryController(RecoveryService service) { this.service=service; }
    @PostMapping("/catalog") public JsonNode catalog(@PathVariable Long databaseId) { return service.catalog(databaseId); }
    @GetMapping("/preparations/{id}") public JsonNode preparation(@PathVariable Long databaseId,@PathVariable Long id) { return service.preparation(databaseId,id); }
    @PostMapping("/preview") public JsonNode preview(@PathVariable Long databaseId,@RequestBody RecoveryService.PlanRequest request) { return service.preview(databaseId,request); }
    @PostMapping public RecoveryRun create(@PathVariable Long databaseId,@RequestBody RecoveryService.PlanRequest request) { return service.create(databaseId,request); }
    @GetMapping public List<RecoveryRun> history(@PathVariable Long databaseId) { return service.history(databaseId); }
    @GetMapping("/{id}") public RecoveryRun get(@PathVariable Long databaseId,@PathVariable Long id) { return service.get(databaseId,id); }
    @PostMapping("/{id}/execute") public RecoveryRun execute(@PathVariable Long databaseId,@PathVariable Long id) { return service.execute(databaseId,id,false); }
    @PostMapping("/{id}/retry") public RecoveryRun retry(@PathVariable Long databaseId,@PathVariable Long id) { return service.execute(databaseId,id,true); }
    @PostMapping("/{id}/reverify") public RecoveryRun reverify(@PathVariable Long databaseId,@PathVariable Long id) { return service.reverify(databaseId,id); }
    @PostMapping("/{id}/approve") public RecoveryRun approve(@PathVariable Long databaseId,@PathVariable Long id) { return service.approve(databaseId,id); }
    @PostMapping("/{id}/switch") public void switchService(@PathVariable Long databaseId,@PathVariable Long id) { service.switchService(databaseId,id); }
}
