package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.backup.application.RestoreVerifyTaskPayloadFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class ProtectionPayloadTest {
    @Test
    void policyBackupVerificationUsesIsolatedVersionedTarget() throws Exception {
        var json = new ObjectMapper();
        var factory = new RestoreVerifyTaskPayloadFactory(json);
        var payload =
                factory.createRestoreVerifyTaskPayloadJson(
                        1L,
                        2L,
                        "{\"databaseId\":7,\"databaseName\":\"orders\",\"host\":\"source\",\"port\":3306,\"protection\":true}",
                        "{\"status\":\"VERIFIED\",\"backupFile\":\"/backups/orders.sql\",\"checksumSha256\":\"hash\",\"serverVersion\":\"8.4.13\",\"sourceBound\":true}");
        var node = json.readTree(payload);
        assertThat(node.path("isolated").asBoolean()).isTrue();
        assertThat(node.path("serverVersion").asText()).isEqualTo("8.4.13");
        assertThat(node.path("candidateId").asText()).matches("[a-f0-9-]{36}");
    }
}
