package com.dbfleetops.database.domain;

/** 관리 DB의 연결·업무 식별 값이다. HTTP 요청과 인증 비밀은 포함하지 않는다. */
public record DatabaseRegistration(
        String name,
        String host,
        int port,
        String databaseName,
        DatabaseEngine engine,
        String environment,
        String serviceName,
        String owner,
        String description) {}
