package com.dbfleetops.topology.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dbfleetops.operation.task.domain.OperationTaskType;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class InstanceTaskResultTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final String PROVISION_RESULT =
            """
            {"verified":true,"instanceId":"instance","hostId":"host","runtimeId":"container",
             "serverUuid":"55b4a773-48aa-4ea8-8836-55527c04f4ac","publishedPort":33066}
            """;

    @Test
    void acceptsValidProvisioningResult() throws Exception {
        var result = InstanceTaskResult.parse(objectMapper, PROVISION_RESULT, true);
        assertThatCode(() -> validateProvisioning(result, true, false)).doesNotThrowAnyException();
        assertThat(result.runtimeId()).isEqualTo("container");
        assertThat(result.publishedPort()).isEqualTo(33066);
    }

    @Test
    void rejectsChangedTargetAndCancellationEvenWhenAgentReportsVerification() throws Exception {
        var result = InstanceTaskResult.parse(objectMapper, PROVISION_RESULT, true);
        assertThatThrownBy(() -> validateProvisioning(result, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> validateProvisioning(result, true, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                result.validate(
                                        OperationTaskType.MYSQL_INSTANCE_PROVISION,
                                        true,
                                        true,
                                        false,
                                        "replacement",
                                        "host"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 65536})
    void rejectsPortsOutsideNetworkRange(int port) throws Exception {
        var result =
                InstanceTaskResult.parse(
                        objectMapper,
                        PROVISION_RESULT.replace("33066", Integer.toString(port)),
                        true);
        assertThatThrownBy(() -> validateProvisioning(result, true, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(result.runtimeId()).isEqualTo("container");
    }

    @Test
    void failureReportDoesNotParseUntrustedPayload() throws Exception {
        var result = InstanceTaskResult.parse(objectMapper, "invalid-json", false);
        assertThat(result.runtimeId()).isEmpty();
        assertThatThrownBy(
                        () ->
                                result.validate(
                                        OperationTaskType.MYSQL_INSTANCE_PROVISION,
                                        false,
                                        true,
                                        false,
                                        "instance",
                                        "host"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retirementRequiresStoppedStateWithoutProvisioningFields() throws Exception {
        var result =
                InstanceTaskResult.parse(
                        objectMapper,
                        """
                        {"verified":true,"instanceId":"instance","hostId":"host","state":"STOPPED"}
                        """,
                        true);
        assertThatCode(
                        () ->
                                result.validate(
                                        OperationTaskType.MYSQL_INSTANCE_RETIRE,
                                        true,
                                        true,
                                        false,
                                        "instance",
                                        "host"))
                .doesNotThrowAnyException();
        var running =
                InstanceTaskResult.parse(
                        objectMapper,
                        """
                        {"verified":true,"instanceId":"instance","hostId":"host","state":"RUNNING"}
                        """,
                        true);
        assertThatThrownBy(
                        () ->
                                running.validate(
                                        OperationTaskType.MYSQL_INSTANCE_RETIRE,
                                        true,
                                        true,
                                        false,
                                        "instance",
                                        "host"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void validateProvisioning(
            InstanceTaskResult result, boolean targetUnchanged, boolean cancellationRequested) {
        result.validate(
                OperationTaskType.MYSQL_INSTANCE_PROVISION,
                true,
                targetUnchanged,
                cancellationRequested,
                "instance",
                "host");
    }
}
