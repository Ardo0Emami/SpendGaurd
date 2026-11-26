package ai.spendguard.assessment.persistence;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Transactional outbox SQL (03 section 8). The claim statement is the production statement of 8.2 (D2):
 * {@code UPDLOCK, READPAST, READCOMMITTEDLOCK}, no ROWLOCK, only due PENDING rows. {@code outbox_task} must never get
 * triggers: UPDATE ... OUTPUT without INTO is illegal on a table with enabled triggers.
 */
@Repository
public class OutboxTaskRepository {

    public record ClaimedTask(UUID id, UUID tenantId, UUID payloadRef, int attempts) {}

    public record ReapResult(int requeued, List<UUID> deadPayloadRefs) {}

    static final String CLAIM_SQL = """
            WITH due AS (
              SELECT TOP (:batch) *
              FROM outbox_task WITH (UPDLOCK, READPAST, READCOMMITTEDLOCK)
              WHERE status = 'PENDING' AND next_attempt_at <= SYSUTCDATETIME()
              ORDER BY next_attempt_at, id
            )
            UPDATE due
            SET status = 'IN_PROGRESS',
                attempts = attempts + 1,
                locked_by = :workerId,
                locked_until = DATEADD(SECOND, :leaseSeconds, SYSUTCDATETIME())
            OUTPUT inserted.id, inserted.tenant_id, inserted.payload_ref, inserted.attempts
            """;

    private final JdbcClient jdbc;

    public OutboxTaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(UUID id, UUID tenantId, UUID payloadRef, String idempotencyKey, LocalDateTime nextAttemptAtUtc,
                        int maxAttempts, String correlationId) {
        jdbc.sql("""
                        INSERT INTO outbox_task (id, tenant_id, type, payload_ref, status, max_attempts, next_attempt_at,
                                                 idempotency_key, correlation_id)
                        VALUES (:id, :tenantId, 'ML_SCORE', :payloadRef, 'PENDING', :maxAttempts, :next, :key, :corr)
                        """)
                .param("id", id).param("tenantId", tenantId).param("payloadRef", payloadRef)
                .param("maxAttempts", maxAttempts).param("next", nextAttemptAtUtc)
                .param("key", idempotencyKey).param("corr", correlationId)
                .update();
    }

    /** Claims up to {@code batch} due PENDING tasks. Runs in the caller's (short) transaction; the lease is the ownership proof afterwards. */
    public List<ClaimedTask> claim(int batch, String workerId, int leaseSeconds) {
        return jdbc.sql(CLAIM_SQL)
                .param("batch", batch).param("workerId", workerId).param("leaseSeconds", leaseSeconds)
                .query((rs, n) -> new ClaimedTask(
                        UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("tenant_id")),
                        UUID.fromString(rs.getString("payload_ref")), rs.getInt("attempts")))
                .list();
    }

    /** Fenced completion: 0 rows means the lease was taken over (stale worker); the caller discards its result. */
    public boolean completeFenced(UUID id, int claimedAttempts, String workerId) {
        return jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'DONE', completed_at = SYSUTCDATETIME(), locked_by = NULL, locked_until = NULL
                        WHERE id = :id AND status = 'IN_PROGRESS' AND attempts = :attempts AND locked_by = :worker
                        """)
                .param("id", id).param("attempts", claimedAttempts).param("worker", workerId)
                .update() == 1;
    }

    /** Fenced DONE that also records the last error code (terminal, non-retryable outcome that was processed). */
    public boolean completeFenced(UUID id, int claimedAttempts, String workerId, String lastErrorCode) {
        return jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'DONE', completed_at = SYSUTCDATETIME(), locked_by = NULL, locked_until = NULL, last_error_code = :code
                        WHERE id = :id AND status = 'IN_PROGRESS' AND attempts = :attempts AND locked_by = :worker
                        """)
                .param("id", id).param("attempts", claimedAttempts).param("worker", workerId).param("code", lastErrorCode)
                .update() == 1;
    }

    /** Fenced return to PENDING with backoff after a transient failure (attempts preserved). */
    public boolean rescheduleFenced(UUID id, int claimedAttempts, String workerId, LocalDateTime nextAttemptAtUtc, String lastErrorCode) {
        return jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'PENDING', next_attempt_at = :next, last_error_code = :code, locked_by = NULL, locked_until = NULL
                        WHERE id = :id AND status = 'IN_PROGRESS' AND attempts = :attempts AND locked_by = :worker
                        """)
                .param("id", id).param("attempts", claimedAttempts).param("worker", workerId)
                .param("next", nextAttemptAtUtc).param("code", lastErrorCode).update() == 1;
    }

    /** Fenced DEAD: transient failures exhausted the attempt budget. */
    public boolean deadFenced(UUID id, int claimedAttempts, String workerId, String lastErrorCode) {
        return jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'DEAD', completed_at = SYSUTCDATETIME(), last_error_code = :code, locked_by = NULL, locked_until = NULL
                        WHERE id = :id AND status = 'IN_PROGRESS' AND attempts = :attempts AND locked_by = :worker
                        """)
                .param("id", id).param("attempts", claimedAttempts).param("worker", workerId).param("code", lastErrorCode)
                .update() == 1;
    }

    /**
     * The sole lease-recovery path (03 section 8.4). Expired leases at max attempts become DEAD (the caller then moves the
     * ml_assessment to UNAVAILABLE under the revision lock); the others return to PENDING, attempts preserved.
     */
    public ReapResult reap() {
        List<UUID> dead = jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'DEAD', last_error_code = 'WORKER_ABANDONED', completed_at = SYSUTCDATETIME(),
                            locked_by = NULL, locked_until = NULL
                        OUTPUT inserted.payload_ref
                        WHERE status = 'IN_PROGRESS' AND locked_until < SYSUTCDATETIME() AND attempts >= max_attempts
                        """)
                .query((rs, n) -> UUID.fromString(rs.getString(1)))
                .list();
        int requeued = jdbc.sql("""
                        UPDATE outbox_task
                        SET status = 'PENDING', next_attempt_at = SYSUTCDATETIME(), locked_by = NULL, locked_until = NULL
                        WHERE status = 'IN_PROGRESS' AND locked_until < SYSUTCDATETIME() AND attempts < max_attempts
                        """)
                .update();
        return new ReapResult(requeued, dead);
    }
}
