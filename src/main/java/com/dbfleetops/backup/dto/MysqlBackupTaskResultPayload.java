package com.dbfleetops.backup.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record MysqlBackupTaskResultPayload(
        String status,
        String backupFile,
        Long fileSizeBytes,
        String checksumSha256,
        String createdAt,
        String message) {}
