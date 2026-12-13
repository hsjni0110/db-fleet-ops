package com.dbfleetops.topology.domain;

import jakarta.persistence.*;
import lombok.Getter;
import java.util.UUID;

/** 서비스 계정은 생성 요청 전에 암호화 참조로 저장한다. */
@Entity @Getter
public class ProvisioningCredential {
    @Id private String id;
    private String username;
    @Column(length=1000) private String encryptedPassword;
    protected ProvisioningCredential() {}
    public ProvisioningCredential(String username, String encryptedPassword) {
        this.id=UUID.randomUUID().toString(); this.username=username; this.encryptedPassword=encryptedPassword;
    }
}
