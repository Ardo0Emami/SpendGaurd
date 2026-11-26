package ai.spendguard.shared.idempotency;

import ai.spendguard.shared.crypto.Sha256;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The idempotency contract of Doc/10 section 1.2: scope (tenant, user, operation, key), request hash over operation + path
 * params + body, 24 h retention, replay of the stored body, 422 on a different payload, error responses never stored. The
 * idempotency row is inserted first and completed last inside the command's own transaction, so there is no window with state
 * changed and key unknown (or the reverse). A concurrent request with the same key blocks on the unique index until the first
 * commits, then replays.
 */
@Service
public class IdempotencyService {

    public record Result(int status, String body, boolean replayed) {}

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{16,64}");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper json;

    public IdempotencyService(JdbcClient jdbc, PlatformTransactionManager tm, IdGenerator ids, Clock clock, ObjectMapper json) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
        this.ids = ids;
        this.clock = clock;
        this.json = json;
    }

    /** Missing header is 400 IDEMPOTENCY_KEY_REQUIRED when {@code required}; a malformed key is always 400. */
    public static String requireKey(String header, boolean required) {
        if (header == null || header.isBlank()) {
            if (required) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "The Idempotency-Key header is required.");
            }
            return null;
        }
        if (!KEY.matcher(header).matches()) {
            throw new ApiException(ErrorCode.INVALID_IDEMPOTENCY_KEY, "The Idempotency-Key must be 16-64 characters of [A-Za-z0-9._:-].");
        }
        return header;
    }

    /** SHA-256 over the canonical {operation, path params, body}. */
    public String hash(String operation, Map<String, String> pathParams, Object body) {
        try {
            Map<String, Object> canonical = body == null ? new TreeMap<>()
                    : json.convertValue(body, new TypeReference<TreeMap<String, Object>>() { });
            return Sha256.hex(operation + "\n" + new TreeMap<>(pathParams) + "\n" + json.writeValueAsString(canonical));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String keyHash(String key) {
        return Sha256.hex(key);
    }

    /** Runs {@code command} in a transaction together with the idempotency row; {@code command} returns the response object. */
    public Result run(UUID tenantId, UUID userId, String operation, String key, String requestHash, int status, Supplier<Object> command) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return tx.execute(s -> inner(tenantId, userId, operation, key, requestHash, status, command));
            } catch (Race r) {
                // the other request committed meanwhile: the loop re-reads and replays
            }
        }
        throw new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS, "A request with this Idempotency-Key is still being processed.").retryAfter(1);
    }

    /** The stored response for a live key (replayed), empty when unseen; 422 when the key was used with a different request. */
    public java.util.Optional<Result> peek(UUID tenantId, UUID userId, String operation, String key, String requestHash) {
        var existing = jdbc.sql("""
                        SELECT request_hash, response_status, response_body FROM idempotency_record
                        WHERE tenant_id = :t AND actor_user_id = :u AND operation = :o AND idempotency_key = :k AND expires_at > :now
                        """).param("t", tenantId).param("u", userId).param("o", operation).param("k", key).param("now", Wire.utc(clock))
                .query((rs, i) -> new String[]{rs.getString(1).trim(), rs.getString(2), rs.getString(3)}).optional();
        if (existing.isEmpty()) {
            return java.util.Optional.empty();
        }
        if (!existing.get()[0].equals(requestHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "The Idempotency-Key was already used with a different request.");
        }
        if (existing.get()[1] == null) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS, "An identical request is in progress.").retryAfter(1);
        }
        return java.util.Optional.of(new Result(Integer.parseInt(existing.get()[1]), existing.get()[2], true));
    }

    private Result inner(UUID tenantId, UUID userId, String operation, String key, String requestHash, int status, Supplier<Object> command) {
        LocalDateTime now = Wire.utc(clock);
        jdbc.sql("DELETE FROM idempotency_record WHERE tenant_id = :t AND actor_user_id = :u AND operation = :o AND idempotency_key = :k AND expires_at <= :now")
                .param("t", tenantId).param("u", userId).param("o", operation).param("k", key).param("now", now).update();
        var replay = peek(tenantId, userId, operation, key, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }
        UUID id = ids.newId();
        try {
            jdbc.sql("""
                            INSERT INTO idempotency_record (id, tenant_id, actor_user_id, operation, idempotency_key, request_hash, created_at, expires_at)
                            VALUES (:id, :t, :u, :o, :k, :h, :now, :exp)
                            """).param("id", id).param("t", tenantId).param("u", userId).param("o", operation).param("k", key)
                    .param("h", requestHash).param("now", now).param("exp", now.plusHours(24)).update();
        } catch (DuplicateKeyException e) {
            throw new Race();
        }
        Object response = command.get();
        String body;
        try {
            body = json.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.sql("UPDATE idempotency_record SET response_status = :s, response_body = :b WHERE id = :id")
                .param("s", status).param("b", body).param("id", id).update();
        return new Result(status, body, false);
    }

    private static final class Race extends RuntimeException {
        Race() {
            super(null, null, false, false);
        }
    }
}
