package com.dbfleetops.backup.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties({"binlogPosition", "sourceServerUuid", "scope"})
public record MysqlBackupTaskResultPayload(String status, String backupFile, Long fileSizeBytes,
        String checksumSha256, String createdAt, String message) {
}
