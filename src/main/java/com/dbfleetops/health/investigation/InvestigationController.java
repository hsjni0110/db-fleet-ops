package com.dbfleetops.health.investigation;

import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/investigations")
public class InvestigationController {
    private final InvestigationService service;
    public InvestigationController(InvestigationService service) { this.service=service; }
    @PostMapping public InvestigationService.Observation capture(@PathVariable Long databaseId) { return service.capture(databaseId); }
    @GetMapping public List<InvestigationService.Observation> history(@PathVariable Long databaseId,@RequestParam Instant from,@RequestParam Instant to) { return service.history(databaseId,from,to); }
    @GetMapping("/{id}") public InvestigationService.Observation get(@PathVariable Long databaseId,@PathVariable Long id) { return service.get(databaseId,id); }
    @GetMapping("/{id}/plans") public List<DiagnosticEvidence> plans(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam String execution) { return service.plans(databaseId,id,execution); }
    @PostMapping("/{id}/plans") public DiagnosticEvidence plan(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam String execution,@RequestParam(defaultValue="false") boolean estimate) { return service.plan(databaseId,id,execution,estimate); }
    @GetMapping("/{id}/indexes") public List<DiagnosticEvidence> savedIndexes(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam String execution) { return service.savedIndexes(databaseId,id,execution); }
    @PostMapping("/{id}/indexes") public DiagnosticEvidence indexes(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam String execution,@RequestParam String schema,@RequestParam String table) { return service.indexes(databaseId,id,execution,schema,table); }
    @GetMapping("/{id}/request-matches") public List<String> matches(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam String request) { return service.requestMatches(databaseId,id,request); }
    @PostMapping("/request-traces") public InvestigationService.RequestTrace trace(@PathVariable Long databaseId,@RequestBody InvestigationService.RequestTrace trace) { return service.addTrace(databaseId,trace); }
    @GetMapping("/{id}/request-traces") public List<InvestigationService.RequestTrace> traces(@PathVariable Long databaseId,@PathVariable Long id,@RequestParam long thread,@RequestParam long session,@RequestParam(required=false) String execution,@RequestParam(required=false) String transaction) { return service.traces(databaseId,id,thread,session,execution,transaction); }
}
