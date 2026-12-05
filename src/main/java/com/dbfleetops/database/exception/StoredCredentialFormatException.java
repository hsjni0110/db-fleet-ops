package com.dbfleetops.database.exception;

public class StoredCredentialFormatException extends IllegalStateException {
    public StoredCredentialFormatException() {
        super("저장된 접속 비밀번호의 형식을 읽을 수 없습니다. 현재 비밀번호로 접속 정보를 다시 저장하세요.");
    }
}
