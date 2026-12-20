package com.dbfleetops.ha.domain;

import java.time.Instant;

public class TransitionGate {
    public enum Intent {
        HA_FAILOVER,
        PLANNED_SWITCHOVER,
        PITR_CUTOVER
    }

    public record Source(boolean fenced, boolean finalGtidKnown) {}

    public record Candidate(
            String instanceId,
            boolean verifiedWholeSeed,
            boolean finalGtidIncluded,
            boolean errantFree) {}

    public record Binding(
            Long recoveryRunId,
            String targetInstanceId,
            String candidateVersion,
            String verificationVersion,
            String ruleVersion,
            long topologyVersion,
            String scope,
            String exclusions) {}

    public record Approval(
            Binding approved,
            Binding current,
            Instant expiresAt,
            boolean fullServiceScope,
            boolean exclusionsAccepted,
            boolean reprocessingImpactAccepted) {}

    public String rejection(
            Intent intent, Source source, Candidate candidate, Approval approval, Instant now) {
        if (intent == null || source == null || candidate == null || !source.fenced()) {
            return "기존 Primary의 실제 쓰기 차단이 확인되지 않았습니다.";
        }
        if (intent == Intent.PITR_CUTOVER) {
            if (approval == null
                    || approval.approved() == null
                    || approval.current() == null
                    || approval.expiresAt() == null
                    || !now.isBefore(approval.expiresAt())
                    || !complete(approval.current())
                    || !approval.approved().equals(approval.current())
                    || !candidate.instanceId().equals(approval.current().targetInstanceId())
                    || !approval.fullServiceScope()
                    || !approval.exclusionsAccepted()
                    || !approval.reprocessingImpactAccepted()) {
                return "전체 서비스 범위와 제외 데이터·재처리 영향을 확인한 최신 승인이 필요합니다.";
            }
            return null;
        }
        if (!source.finalGtidKnown()
                || !candidate.verifiedWholeSeed()
                || !candidate.finalGtidIncluded()
                || !candidate.errantFree()) {
            return "최종 GTID·전체 seed 출처·누락 및 독립 트랜잭션 검증이 필요합니다.";
        }
        return null;
    }

    private boolean complete(Binding binding) {
        return binding.recoveryRunId() != null
                && binding.recoveryRunId() > 0
                && binding.topologyVersion() > 0
                && java.util.stream.Stream.of(
                                binding.targetInstanceId(),
                                binding.candidateVersion(),
                                binding.verificationVersion(),
                                binding.ruleVersion(),
                                binding.scope(),
                                binding.exclusions())
                        .allMatch(value -> value != null && !value.isBlank());
    }
}
