package ai.spendguard.identity.persistence;

import ai.spendguard.shared.db.Applock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionOperations;

/**
 * First platform administrator, serialized per 05 section 3.8 (C1). Under READ_COMMITTED_SNAPSHOT a transaction alone does
 * not stop two concurrent requests from both reading "no admin" and both inserting, hence: transaction-owned applock first,
 * then a locking (READCOMMITTEDLOCK) admin-exists read, then the insert and the audit event in the same transaction.
 */
@Repository
public class PlatformBootstrapRepository {

    public enum Result { CREATED, CLOSED, BUSY }

    static final String RESOURCE = "spendguard:platform-bootstrap";
    static final int LOCK_TIMEOUT_MS = 10_000;

    private final JdbcClient jdbc;
    private final TransactionOperations tx;

    public PlatformBootstrapRepository(JdbcClient jdbc, TransactionOperations tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** The caller verifies the setup token BEFORE this call (a wrong token never takes the lock). */
    public Result bootstrap(UUID userId, String email, String emailNormalized, String displayName, String passwordHash,
                            UUID auditId, String correlationId, LocalDateTime nowUtc) {
        return tx.execute(status -> {
            if (!Applock.tryExclusive(jdbc, RESOURCE, LOCK_TIMEOUT_MS)) {
                return Result.BUSY; // nothing written
            }
            Integer admins = jdbc.sql("SELECT COUNT(*) FROM user_account WITH (READCOMMITTEDLOCK) WHERE is_platform_admin = 1")
                    .query(Integer.class).single();
            if (admins != null && admins > 0) {
                return Result.CLOSED;
            }
            insertAdminAndAudit(userId, email, emailNormalized, displayName, passwordHash, auditId, correlationId, nowUtc);
            return Result.CREATED;
        });
    }

    /** Insert part, exposed so the negative-control test can run the same writes without the serialization. */
    public void insertAdminAndAudit(UUID userId, String email, String emailNormalized, String displayName, String passwordHash,
                                    UUID auditId, String correlationId, LocalDateTime nowUtc) {
        jdbc.sql("""
                        INSERT INTO user_account (id, email, email_normalized, display_name, password_hash, is_platform_admin,
                                                  password_changed_at, created_at, updated_at)
                        VALUES (:id, :email, :norm, :name, :hash, 1, :now, :now, :now)
                        """)
                .param("id", userId).param("email", email).param("norm", emailNormalized)
                .param("name", displayName).param("hash", passwordHash).param("now", nowUtc)
                .update();
        jdbc.sql("""
                        INSERT INTO audit_event (id, tenant_id, actor_type, actor_id, resource_type, resource_id, action, outcome,
                                                 correlation_id, occurred_at)
                        VALUES (:id, NULL, 'USER', :user, 'USER_ACCOUNT', :user, 'PLATFORM_BOOTSTRAPPED', 'SUCCESS', :corr, :now)
                        """)
                .param("id", auditId).param("user", userId).param("corr", correlationId).param("now", nowUtc)
                .update();
    }
}
