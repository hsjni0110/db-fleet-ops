package com.dbfleetops.recovery;

import static org.springframework.util.Assert.state;

import jakarta.persistence.*;

import lombok.Getter;

import java.time.Instant;
import java.util.*;

@Entity
@Getter
public class RecoveryRun {
    private static final java.time.Duration APPROVAL_VALIDITY = java.time.Duration.ofMinutes(10);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Version private long version;
    private Long databaseId;
    private Long agentId;
    private Long jobId;

    void bindAgent(Long agent) {
        agentId = agent;
    }

    void attachJob(Long job) {
        jobId = job;
    }

    private boolean artifactsReleased;

    void releaseArtifacts() {
        state(!running(), "복구 실행 중에는 참조를 해제할 수 없습니다.");
        artifactsReleased = true;
    }

    private String purpose;
    private String status = "PLANNED";
    private String candidateId;
    private String candidateVersion;
    private Instant createdAt = Instant.now();
    private Instant approvedAt;
    private Instant approvalExpiresAt;
    private String approvalClusterId;
    private long approvalTopologyVersion;
    private String approvalCandidateId;
    private String approvalCandidateVersion;

    @Column(length = 2000)
    private String summary = "복구 계획 확인 대기";

    @Lob
    @Column(columnDefinition = "LONGTEXT")
    private String planJson;

    @ElementCollection(fetch = FetchType.EAGER)
    @MapKeyColumn(name = "check_key")
    @Column(name = "expected_value")
    private Map<String, String> expectations = new LinkedHashMap<>();

    @ElementCollection(fetch = FetchType.EAGER)
    private List<CheckResult> results = new ArrayList<>();

    protected RecoveryRun() {}

    RecoveryRun(
            Long databaseId, String purpose, String planJson, Map<String, String> expectations) {
        this.databaseId = databaseId;
        this.purpose = purpose;
        this.planJson = planJson;
        this.expectations.putAll(expectations);
        state(
                expectations.containsKey("technical") && expectations.size() > 1,
                "필수 검사와 데이터 기대값이 필요합니다.");
    }

    public record Check(String key, String label, String actual, String error) {}

    @Embeddable
    @Getter
    public static class CheckResult {
        private String checkKey;
        private String label;
        private String expectedValue;
        private String actualValue;
        private String status;

        @Column(length = 2000)
        private String message;

        protected CheckResult() {}

        CheckResult(String key, String expected, Check check) {
            checkKey = key;
            label = check == null ? key.replace("request:", "요청 ") : check.label();
            expectedValue = expected;
            actualValue = check == null ? null : check.actual();
            status =
                    check == null || check.error() != null || check.actual() == null
                            ? "ERROR"
                            : expected.equals(actualValue) ? "PASSED" : "FAILED";
            message =
                    status.equals("ERROR")
                            ? check != null && check.error() != null
                                    ? check.error()
                                    : "검증 미실행. 연결 및 권한 확인 필요"
                            : status.equals("FAILED")
                                    ? label
                                            + " 불일치 · 기대값 "
                                            + expected
                                            + " / 실제값 "
                                            + actualValue
                                            + " · 계획 수정 후 재복구 필요"
                                    : "일치";
        }
    }

    boolean running() {
        return List.of("RESTORING", "REPLAYING", "VERIFYING", "APPROVING").contains(status);
    }

    void start() {
        state(status.equals("PLANNED"), "실행 완료 계획 · 결과 확인 필요");
        freshCandidate();
    }

    private void freshCandidate() {
        state(!artifactsReleased, "백업 참조가 해제된 계획입니다. 새 계획이 필요합니다.");
        candidateId = UUID.randomUUID().toString();
        candidateVersion = null;
        clearApproval();
        clearApprovalBasis();
        results.clear();
        status = "RESTORING";
        summary = "백업 복원 중 · 신규 인스턴스";
    }

    void rebuild() {
        state(!running() && !status.equals("PLANNED"), "중복 복구 실행 차단");
        freshCandidate();
    }

    void replaying() {
        state(status.equals("RESTORING"), "백업 복원 상태가 아닙니다.");
        status = "REPLAYING";
        summary = "binlog 재생 중 · 승인 계획 기준";
    }

    void verifying() {
        state(List.of("RESTORING", "REPLAYING").contains(status), "복구 실행 상태가 아닙니다.");
        status = "VERIFYING";
        summary = "복구 인스턴스 정합성 검증 중";
    }

    void reverify() {
        state(
                List.of("CHECK_ERROR", "PASSED", "APPROVED").contains(status),
                "데이터 불일치 · 계획 수정 후 재복구 필요");
        status = "VERIFYING";
        clearApproval();
        clearApprovalBasis();
        results.clear();
        candidateVersion = null;
        summary = "복구 인스턴스 재검증 중";
    }

    void complete(String candidate, String fingerprint, List<Check> checks) {
        state(
                status.equals("VERIFYING") && Objects.equals(candidateId, candidate),
                "이번 복구 후보의 검증 결과가 아닙니다.");
        state(fingerprint != null && !fingerprint.isBlank(), "복구 후보의 데이터 식별값이 없습니다.");
        clearApproval();
        Map<String, Check> indexed = new HashMap<>();
        for (var check : checks) state(indexed.put(check.key(), check) == null, "중복 검사 결과입니다.");
        results.clear();
        expectations.forEach(
                (key, value) -> results.add(new CheckResult(key, value, indexed.get(key))));
        candidateVersion = fingerprint;
        var failed = results.stream().filter(r -> r.status.equals("FAILED")).findFirst();
        boolean errors = results.stream().anyMatch(r -> r.status.equals("ERROR"));
        status = failed.isPresent() ? "DATA_FAILED" : errors ? "CHECK_ERROR" : "PASSED";
        summary =
                failed.map(CheckResult::getMessage)
                        .orElseGet(
                                () ->
                                        results.stream()
                                                .filter(r -> r.status.equals("ERROR"))
                                                .findFirst()
                                                .map(r -> r.label + ": " + r.message)
                                                .orElse("필수 검증 통과. 계획 기대값 일치"));
    }

    void beginApproval() {
        state(status.equals("PASSED"), "전환 차단 · 필수 검증 미통과");
        status = "APPROVING";
        summary = "전환 승인 검증 중";
    }

    void finishApproval(String candidate, String fingerprint, List<Check> checks) {
        state(status.equals("APPROVING"), "승인 검증 상태 불일치");
        if (!Objects.equals(candidateId, candidate)
                || !Objects.equals(candidateVersion, fingerprint)) {
            invalidate("검증 무효 · 인스턴스 변경 · 재복구 필요");
            return;
        }
        status = "VERIFYING";
        complete(candidate, fingerprint, checks);
        if (status.equals("PASSED")) approve();
    }

    void fail(String message) {
        clearApproval();
        if (status.equals("APPROVING")) {
            invalidate(message);
            return;
        }
        status = status.equals("VERIFYING") ? "CHECK_ERROR" : "EXECUTION_FAILED";
        candidateVersion = null;
        results.clear();
        summary = message;
    }

    void invalidate(String message) {
        clearApproval();
        clearApprovalBasis();
        status = "STALE";
        candidateVersion = null;
        results.clear();
        summary = message;
    }

    void approve() {
        state(
                status.equals("PASSED")
                        && candidateVersion != null
                        && !results.isEmpty()
                        && results.size() == expectations.size()
                        && results.stream().allMatch(r -> r.status.equals("PASSED")),
                "전환 승인 차단 · 현재 인스턴스 필수 검증 미통과");
        status = "APPROVED";
        approvedAt = Instant.now();
        approvalExpiresAt = approvedAt.plus(APPROVAL_VALIDITY);
        summary = "전환 승인 완료 · 10분간 유효 · 서비스 전환 미실행";
    }

    public void switched() {
        state("APPROVED".equals(status), "승인되지 않은 복구본 전환 금지");
        status = "SWITCHED";
        summary = "서비스 전환 완료 · 새 Primary 보호 복원 상태는 클러스터에서 확인";
        clearApproval();
    }

    public boolean hasCurrentApproval(Instant now) {
        return "APPROVED".equals(status)
                && !artifactsReleased
                && approvedAt != null
                && approvalExpiresAt != null
                && !now.isBefore(approvedAt)
                && now.isBefore(approvalExpiresAt);
    }

    private void clearApproval() {
        approvedAt = null;
        approvalExpiresAt = null;
    }

    public void captureApprovalTopology(String clusterId, long topologyVersion) {
        state("PASSED".equals(status), "현재 검증 통과 후보만 승인 근거를 고정할 수 있습니다.");
        approvalClusterId = clusterId;
        approvalTopologyVersion = topologyVersion;
        approvalCandidateId = candidateId;
        approvalCandidateVersion = candidateVersion;
    }

    private void clearApprovalBasis() {
        approvalClusterId = null;
        approvalTopologyVersion = 0;
        approvalCandidateId = null;
        approvalCandidateVersion = null;
    }
}
