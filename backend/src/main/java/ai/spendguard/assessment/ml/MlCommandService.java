package ai.spendguard.assessment.ml;

import ai.spendguard.assessment.persistence.MlAssessmentRepository;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.modelregistry.ModelRegistryService;
import ai.spendguard.modelregistry.ModelVersionView;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.CorrelationIdFilter;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Authorized retry and reassessment (08 section 6.3, D14) with Idempotency-Key. The state x action matrix is enforced by
 * {@link MlAssessmentRepository} under the revision lock; this class adds scoping, the model resolution (ML verification happens
 * before the transaction) and the idempotent replay.
 */
@Service
public class MlCommandService {

    public record RevisionRef(UUID revisionId, UUID expenseId, int revisionNo, UUID ownerUserId) {}

    /** HTTP status and body of an operation, {@code replayed} when served from the idempotency record. */
    public record Outcome(int status, JsonNode body, boolean replayed) {}

    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9._:-]{16,64}$");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final MlAssessmentRepository assessments;
    private final ModelRegistryService models;
    private final IdempotencyStore idem;
    private final MlAssessmentReader reader;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final SpendGuardProperties props;

    MlCommandService(JdbcClient jdbc, TransactionTemplate tx, MlAssessmentRepository assessments, ModelRegistryService models,
                     IdempotencyStore idem, MlAssessmentReader reader, AuditService audit, IdGenerator ids, Clock clock,
                     ObjectMapper mapper, SpendGuardProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.assessments = assessments;
        this.models = models;
        this.idem = idem;
        this.reader = reader;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.mapper = mapper;
        this.props = props;
    }

    /** Tenant-scoped lookup of a submitted revision plus the expense owner's user id (404 when absent). */
    public RevisionRef resolve(UUID tenantId, UUID expenseId, int revisionNo) {
        return jdbc.sql("""
                        SELECT r.id, r.expense_id, r.revision_no, m.user_id
                        FROM expense_revision r
                        JOIN expense e ON e.tenant_id = r.tenant_id AND e.id = r.expense_id
                        JOIN membership m ON m.tenant_id = e.tenant_id AND m.id = e.employee_membership_id
                        WHERE r.tenant_id = :t AND r.expense_id = :e AND r.revision_no = :n AND r.submitted_at IS NOT NULL
                        """)
                .param("t", tenantId).param("e", expenseId).param("n", revisionNo)
                .query((rs, n) -> new RevisionRef(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("expense_id")),
                        rs.getInt("revision_no"), UUID.fromString(rs.getString("user_id"))))
                .optional().orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The revision was not found."));
    }

    public List<ObjectNode> list(UUID tenantId, RevisionRef rev, boolean includeAttempts) {
        return reader.forRevision(tenantId, rev.revisionId(), includeAttempts);
    }

    public Outcome retry(UUID tenantId, UUID actorUserId, RevisionRef rev, UUID mlAssessmentId, String key) {
        String hash = hash("ML_RETRY", rev.expenseId(), rev.revisionNo(), mlAssessmentId, "");
        return idempotent(tenantId, actorUserId, "ML_RETRY", key, hash,
                () -> models.active().map(ModelVersionView::id),
                activeModel -> {
                    UUID id = assessments.retry(tenantId, rev.revisionId(), mlAssessmentId, ids.newId(), Wire.utc(clock),
                            props.outbox().maxAttempts(), MDC.get(CorrelationIdFilter.MDC_KEY), activeModel.orElse(null));
                    ObjectNode body = reader.one(tenantId, id);
                    audit.record(AuditEntry.user(tenantId, actorUserId, "ML_ASSESSMENT", id, "ML_RETRY_REQUESTED")
                            .expense(rev.expenseId(), rev.revisionNo())
                            .details(Map.of("generation", body.get("generation").asInt(), "status", "PENDING")));
                    return new Outcome(200, body, false);
                });
    }

    public Outcome reassess(UUID tenantId, UUID actorUserId, RevisionRef rev, UUID modelVersionId, String key) {
        String hash = hash("ML_REASSESS", rev.expenseId(), rev.revisionNo(), null, String.valueOf(modelVersionId));
        return idempotent(tenantId, actorUserId, "ML_REASSESS", key, hash,
                () -> resolveTarget(modelVersionId), // may call the ML service: runs before the transaction
                target -> {
                    UUID newId = ids.newId();
                    assessments.reassess(tenantId, rev.expenseId(), rev.revisionId(), newId, ids.newId(), Wire.utc(clock),
                            props.outbox().maxAttempts(), MDC.get(CorrelationIdFilter.MDC_KEY), target.id());
                    audit.record(AuditEntry.user(tenantId, actorUserId, "ML_ASSESSMENT", newId, "ML_REASSESS_REQUESTED")
                            .expense(rev.expenseId(), rev.revisionNo())
                            .details(Map.of("modelVersion", target.version(), "status", "PENDING")));
                    return new Outcome(201, reader.one(tenantId, newId), false);
                });
    }

    private ModelVersionView resolveTarget(UUID modelVersionId) {
        if (modelVersionId == null) {
            return models.active().orElseThrow(() -> new ApiException(ErrorCode.NO_ACTIVE_MODEL, "There is no active model to score with."));
        }
        ModelVersionView m = models.byId(modelVersionId)
                .orElseThrow(() -> new ApiException(ErrorCode.MODEL_NOT_ACTIVATABLE, "The model version is unknown."));
        switch (m.status()) {
            case "ACTIVE" -> { }
            case "REGISTERED" -> models.verifyOrThrow(m);
            default -> throw new ApiException(ErrorCode.MODEL_NOT_ACTIVATABLE, "A retired model cannot be used for reassessment.");
        }
        return m;
    }

    private <P> Outcome idempotent(UUID tenantId, UUID userId, String op, String key, String hash, Supplier<P> prepare,
                                   Function<P, Outcome> apply) {
        if (key == null || key.isBlank()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "The Idempotency-Key header is required.");
        }
        if (!KEY.matcher(key).matches()) {
            throw new ApiException(ErrorCode.INVALID_IDEMPOTENCY_KEY, "The Idempotency-Key must be 16-64 characters of [A-Za-z0-9._:-].");
        }
        Optional<IdempotencyStore.Stored> stored = idem.find(tenantId, userId, op, key);
        if (stored.isPresent()) {
            return replay(stored.get(), hash);
        }
        P prepared = prepare.get();
        try {
            return tx.execute(ts -> {
                idem.begin(tenantId, userId, op, key, hash); // first statement: a concurrent duplicate blocks here, then replays
                Outcome o = apply.apply(prepared);
                idem.complete(tenantId, userId, op, key, o.status(), o.body().toString(), UUID.fromString(o.body().get("id").asText()));
                return o;
            });
        } catch (DuplicateKeyException e) {
            return idem.find(tenantId, userId, op, key).map(s -> replay(s, hash))
                    .orElseThrow(() -> new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS, "An identical request is in progress.").retryAfter(1));
        }
    }

    private Outcome replay(IdempotencyStore.Stored s, String hash) {
        if (!s.requestHash().equals(hash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "The Idempotency-Key was used with a different request.");
        }
        if (s.status() == null) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS, "An identical request is in progress.").retryAfter(1);
        }
        try {
            return new Outcome(s.status(), mapper.readTree(s.body()), true);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hash(String op, UUID expenseId, int revisionNo, UUID ml, String extra) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest((op + "|" + expenseId + "|" + revisionNo + "|" + ml + "|" + extra).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
