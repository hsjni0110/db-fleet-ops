package com.dbfleetops.recovery;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Profile("!worker")
@RestController
@RequestMapping("/api/v1/database-instances/{databaseId}/recovery-rules")
public class RecoveryRuleController {
    private final RecoveryRules rules;

    public RecoveryRuleController(RecoveryRules rules) {
        this.rules = rules;
    }

    /** 활성 DB에 등록된 검증 규칙을 조회합니다. */
    @GetMapping
    public List<RecoveryRules.Input> list(@PathVariable Long databaseId) {
        return rules.list(databaseId);
    }

    /** 쿼리, 규칙 ID와 개수 제한을 검증한 뒤 전체 검증 규칙을 하나의 트랜잭션으로 교체합니다. */
    @PutMapping
    public List<RecoveryRules.Input> save(
            @PathVariable Long databaseId, @RequestBody List<RecoveryRules.Input> inputs) {
        return rules.save(databaseId, inputs);
    }

    /** 유효하지 않은 검증 규칙 요청에 HTTP 400으로 응답합니다. */
    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail invalid(IllegalStateException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }
}
