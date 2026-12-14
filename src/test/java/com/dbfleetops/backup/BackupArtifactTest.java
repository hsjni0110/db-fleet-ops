package com.dbfleetops.backup;

import static org.assertj.core.api.Assertions.*;

import com.dbfleetops.backup.domain.BackupArtifact;

import org.junit.jupiter.api.Test;

class BackupArtifactTest {
    @Test
    void legacyArtifactIsNotSilentlyUpgraded() {
        var artifact =
                new BackupArtifact(
                        91L,
                        7L,
                        3L,
                        "host",
                        "instance",
                        "legacy.sql",
                        "hash",
                        null,
                        null,
                        false,
                        "{}",
                        java.time.Instant.now());
        assertThat(artifact.getState()).isEqualTo("UNKNOWN");
    }
}
