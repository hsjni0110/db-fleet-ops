package com.dbfleetops.recovery;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import java.util.List;

@Profile("!worker")
@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/recovery-rules")
public class RecoveryRuleController {
    private final RecoveryRules rules;
    public RecoveryRuleController(RecoveryRules rules) { this.rules=rules; }
    @GetMapping public List<RecoveryRules.Input> list(@PathVariable Long databaseId) { return rules.list(databaseId); }
    @PutMapping public List<RecoveryRules.Input> save(@PathVariable Long databaseId,@RequestBody List<RecoveryRules.Input> inputs) { return rules.save(databaseId,inputs); }
    @ExceptionHandler(IllegalStateException.class) public ProblemDetail invalid(IllegalStateException e) { return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,e.getMessage()); }
}
