package com.dbfleetops.topology.application;

import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.UUID;

/** 에이전트 결과 해석과 검증을 담당하며 영속 상태를 변경하지 않는다. */
record InstanceTaskResult(JsonNode payload) {
    private static final int MIN_PUBLISHED_PORT = 1;
    private static final int MAX_PUBLISHED_PORT = 65_535;

    static InstanceTaskResult parse(
            ObjectMapper objectMapper, String payload, boolean taskReportedSuccess)
            throws JsonProcessingException {
        return new InstanceTaskResult(
                taskReportedSuccess
                        ? objectMapper.readTree(payload)
                        : objectMapper.createObjectNode());
    }

    String runtimeId() {
        return payload.path("runtimeId").asText();
    }

    String serverUuid() {
        return payload.path("serverUuid").asText();
    }

    int publishedPort() {
        return payload.path("publishedPort").asInt();
    }

    void validate(
            OperationTaskType taskType,
            boolean taskReportedSuccess,
            boolean targetUnchanged,
            boolean cancellationRequested,
            String instanceId,
            String hostId) {
        if (!targetUnchanged
                || !taskReportedSuccess
                || cancellationRequested
                || !payload.path("verified").asBoolean()
                || !instanceId.equals(payload.path("instanceId").asText())
                || !hostId.equals(payload.path("hostId").asText())) {
            throw new IllegalArgumentException("구축 결과의 대상 또는 실행 상태가 일치하지 않습니다.");
        }
        if (taskType == OperationTaskType.MYSQL_INSTANCE_PROVISION) {
            UUID.fromString(serverUuid());
            if (runtimeId().isBlank()
                    || publishedPort() < MIN_PUBLISHED_PORT
                    || publishedPort() > MAX_PUBLISHED_PORT) {
                throw new IllegalArgumentException("구축 결과의 실행 식별 또는 포트가 올바르지 않습니다.");
            }
        } else if (taskType != OperationTaskType.MYSQL_INSTANCE_RETIRE
                || !"STOPPED".equals(payload.path("state").asText())) {
            throw new IllegalArgumentException("정리 결과의 중지 상태가 확인되지 않았습니다.");
        }
    }
}
