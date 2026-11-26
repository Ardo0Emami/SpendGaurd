package ai.spendguard.assessment.ml;

import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Minimal idempotency store over {@code idempotency_record} (10 section 1.2) for ML_RETRY / ML_REASSESS only. The row is inserted
 * FIRST inside the operation's transaction (a concurrent duplicate blocks on the unique key and then replays), and completed
 * with the response before commit. Errors roll the row back (error responses are never stored).
 * NOTE for the orchestrator: unify with the shared idempotency service used by submit/create-expense when it lands.
 */
@Component
class IdempotencyStore {

    record Stored(String requestHash, Integer status, String body) {}

    private final JdbcClient jdbc;
    private final IdGenerator ids;
    private final Clock clock;
    private final java.time.Duration retention;

    IdempotencyStore(JdbcClient jdbc, IdGenerator ids, Clock clock, ai.spendguard.shared.config.SpendGuardProperties props) {
        this.jdbc = jdbc;
        this.ids = ids;
        this.clock = clock;
        this.retention = props.idempotency().retention();
    }

    Optional<Stored> find(UUID tenantId, UUID userId, String operation, String key) {
        return jdbc.sql("""
                        SELECT request_hash, response_status, response_body FROM idempotency_record
                        WHERE tenant_id = :t AND actor_user_id = :u AND operation = :op AND idempotency_key = :k AND expires_at > :now
                        """)
                .param("t", tenantId).param("u", userId).param("op", operation).param("k", key).param("now", Wire.utc(clock))
                .query((rs, n) -> new Stored(rs.getString("request_hash").trim(), rs.getObject("response_status") == null ? null : rs.getInt("response_status"), rs.getString("response_body")))
                .optional();
    }

    /** Throws DuplicateKeyException when the scope already has a live or expired row (expired rows are purged by the retention job). */
    void begin(UUID tenantId, UUID userId, String operation, String key, String hash) {
        var now = Wire.utc(clock);
        jdbc.sql("""
                        INSERT INTO idempotency_record (id, tenant_id, actor_user_id, operation, idempotency_key, request_hash, created_at, expires_at)
                        VALUES (:id, :t, :u, :op, :k, :h, :now, :exp)
                        """)
                .param("id", ids.newId()).param("t", tenantId).param("u", userId).param("op", operation).param("k", key)
                .param("h", hash).param("now", now).param("exp", now.plus(retention)).update();
    }

    void complete(UUID tenantId, UUID userId, String operation, String key, int status, String body, UUID resourceId) {
        jdbc.sql("""
                        UPDATE idempotency_record SET response_status = :s, response_body = :b, resource_type = 'ML_ASSESSMENT', resource_id = :r
                        WHERE tenant_id = :t AND actor_user_id = :u AND operation = :op AND idempotency_key = :k
                        """)
                .param("s", status).param("b", body).param("r", resourceId).param("t", tenantId).param("u", userId)
                .param("op", operation).param("k", key).update();
    }
}
