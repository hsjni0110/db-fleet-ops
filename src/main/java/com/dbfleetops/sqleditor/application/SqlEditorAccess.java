package com.dbfleetops.sqleditor.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 로컬 운영자용 접근키를 검증합니다. DB 자격증명과 별개이며 미설정 시 접근을 차단합니다. */
@Component
public class SqlEditorAccess {
    private final byte[] expected;

    public SqlEditorAccess(@Value("${SQL_EDITOR_ACCESS_TOKEN:}") String token) {
        expected = token.getBytes(StandardCharsets.UTF_8);
    }

    public void require(String supplied) {
        if (expected.length < 32)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "서버에 SQL_EDITOR_ACCESS_TOKEN을 32자 이상 설정하세요.");
        if (supplied == null
                || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "SQL Editor 접근키를 확인하세요.");
    }
}
