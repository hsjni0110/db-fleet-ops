package com.dbfleetops.operation.task.adapter.security;

import com.dbfleetops.database.application.CredentialCipher;
import com.dbfleetops.database.infra.DatabaseCredentialRepository;
import com.dbfleetops.operation.shared.application.required.CredentialReader;
import com.dbfleetops.operation.shared.application.required.CredentialReference;
import com.dbfleetops.operation.shared.application.required.ResolvedTaskCredential;

import org.springframework.stereotype.Component;

import java.util.Optional;

/** 암호화된 Database 계정 저장소와 복호화 기능을 Credential 조회 포트에 연결합니다. */
@Component
public class CredentialSecurityAdapter implements CredentialReader {
    private final DatabaseCredentialRepository credentials;
    private final CredentialCipher cipher;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager em;

    public CredentialSecurityAdapter(
            DatabaseCredentialRepository credentials, CredentialCipher cipher) {
        this.credentials = credentials;
        this.cipher = cipher;
    }

    @Override
    public Optional<CredentialReference> findCredential(Long credentialId) {
        return credentials
                .findById(credentialId)
                .map(value -> new CredentialReference(value.getId(), value.getDatabaseId()));
    }

    @Override
    public Optional<CredentialReference> findCredentialByDatabase(Long databaseId) {
        return credentials
                .findByDatabaseId(databaseId)
                .map(value -> new CredentialReference(value.getId(), value.getDatabaseId()));
    }

    @Override
    public ResolvedTaskCredential resolve(Long credentialId) {
        var credential =
                credentials
                        .findById(credentialId)
                        .orElseThrow(() -> new IllegalArgumentException("Credential not found."));
        return new ResolvedTaskCredential(
                credential.getDatabaseId(),
                credential.getUsername(),
                cipher.decrypt(credential.getEncryptedPassword()));
    }

    @Override
    public ResolvedTaskCredential provisioningServiceCredential(Long databaseId) {
        var d =
                em.createQuery(
                                "select d from InstanceDeployment d, ManagedDatabase db where"
                                        + " db.id=:db and d.id=db.instanceId",
                                com.dbfleetops.topology.domain.InstanceDeployment.class)
                        .setParameter("db", databaseId)
                        .getSingleResult();
        var c =
                em.find(
                        com.dbfleetops.topology.domain.ProvisioningCredential.class,
                        d.getCredentialRef());
        return new ResolvedTaskCredential(
                databaseId, c.getUsername(), cipher.decrypt(c.getEncryptedPassword()));
    }

    @Override
    public ResolvedTaskCredential replicaReadCredential(Long databaseId) {
        var cluster =
                em.createQuery(
                                "select c from DatabaseCluster c where c.primaryDatabaseId=:db",
                                com.dbfleetops.topology.domain.DatabaseCluster.class)
                        .setParameter("db", databaseId)
                        .getSingleResult();
        var credential =
                em.find(
                        com.dbfleetops.topology.domain.ProvisioningCredential.class,
                        cluster.getReadCredentialRef());
        return new ResolvedTaskCredential(
                databaseId,
                credential.getUsername(),
                cipher.decrypt(credential.getEncryptedPassword()));
    }
}
