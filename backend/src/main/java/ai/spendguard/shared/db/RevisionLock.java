package ai.spendguard.shared.db;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Revision lock protocol (D1; 03 section 7.1, 04 section 1).
 *
 * <p>Every transaction that records a decision, completes an ML attempt, retries or reassesses reads the frozen revision
 * first with {@code UPDLOCK, READCOMMITTEDLOCK} (a lock only; the immutable row is never updated; READCOMMITTEDLOCK forces
 * a real lock despite RCSI). Fixed lock order: revision, then {@code ml_assessment}, then {@code expense}, then inserts.
 * No IO (ML call, bundle building) may run while it is held.
 */
public final class RevisionLock {

    private RevisionLock() {}

    /** @return true when the revision exists in the tenant (lock held until the surrounding transaction ends). */
    public static boolean lock(JdbcClient jdbc, UUID tenantId, UUID revisionId) {
        return jdbc.sql("""
                        SELECT 1 FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK)
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", revisionId)
                .query(Integer.class)
                .optional()
                .isPresent();
    }
}
