package ai.spendguard.modelregistry;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Model registry (08 section 5.2): REGISTERED -> ACTIVE -> RETIRED. Exactly one ACTIVE version is enforced by the filtered
 * unique index {@code UX_model_version_one_active}; activation verifies the artifact through the ML service first (no
 * transaction open during that call), then retires the previous ACTIVE and activates the target in one transaction.
 */
@Service
public class ModelRegistryService {

    public static final String SUPPORTED_FEATURE_SCHEMA = "fs-v1";
    private static final Pattern VERSION = Pattern.compile("^(zbase|iforest|hgb)-\\d{4}\\.\\d{1,2}\\.\\d{1,3}$");
    private static final Pattern SHA = Pattern.compile("^[0-9a-f]{64}$");

    public record RegisterModelCommand(String version, String sha256, BigDecimal threshold, String featureSchemaVersion,
                                       String artifactUri, JsonNode metadata) {}

    private static final String COLS = """
            id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold, metadata_json, status,
            registered_at, activated_at, retired_at""";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final ModelVerifier verifier;
    private final ObjectMapper mapper;
    private final IdGenerator ids;
    private final Clock clock;

    public ModelRegistryService(JdbcClient jdbc, TransactionTemplate tx, AuditService audit, ModelVerifier verifier,
                                ObjectMapper mapper, IdGenerator ids, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.verifier = verifier;
        this.mapper = mapper;
        this.ids = ids;
        this.clock = clock;
    }

    public ModelVersionView register(UUID actorUserId, RegisterModelCommand c) {
        validate(c);
        String metadataJson;
        try {
            metadataJson = mapper.writeValueAsString(c.metadata());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw invalid("metadata", "not serializable");
        }
        String algorithm = c.metadata().path("modelType").asText(c.version().substring(0, c.version().indexOf('-')));
        UUID id = ids.newId();
        try {
            tx.executeWithoutResult(s -> {
                jdbc.sql("""
                                INSERT INTO model_version (id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold,
                                                           metadata_json, status, registered_at, registered_by_user_id)
                                VALUES (:id, :v, :alg, :sha, :uri, :fs, :thr, :meta, 'REGISTERED', :now, :by)
                                """)
                        .param("id", id).param("v", c.version()).param("alg", algorithm).param("sha", c.sha256())
                        .param("uri", c.artifactUri()).param("fs", c.featureSchemaVersion()).param("thr", c.threshold())
                        .param("meta", metadataJson).param("now", Wire.utc(clock)).param("by", actorUserId).update();
                audit.record(AuditEntry.user(null, actorUserId, "MODEL_VERSION", id, "MODEL_REGISTERED")
                        .after(Map.of("version", c.version(), "status", "REGISTERED", "sha256", c.sha256(),
                                "threshold", c.threshold().toPlainString(), "featureSchemaVersion", c.featureSchemaVersion())));
            });
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A model with this version or SHA-256 is already registered.");
        }
        return byId(id).orElseThrow();
    }

    /** Verify (ML service, no tx), then one transaction: previous ACTIVE -> RETIRED, target -> ACTIVE. */
    public ModelVersionView activate(UUID actorUserId, UUID modelVersionId) {
        ModelVersionView target = byId(modelVersionId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The model was not found."));
        if ("ACTIVE".equals(target.status())) {
            throw new ApiException(ErrorCode.MODEL_NOT_ACTIVATABLE, "The model is already active.");
        }
        verifyOrThrow(target);
        try {
            tx.executeWithoutResult(s -> {
                LocalDateTime now = Wire.utc(clock);
                Optional<String> previous = jdbc.sql("SELECT version FROM model_version WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE status = 'ACTIVE'")
                        .query(String.class).optional();
                jdbc.sql("UPDATE model_version SET status = 'RETIRED', retired_at = :now WHERE status = 'ACTIVE'").param("now", now).update();
                int n = jdbc.sql("""
                                UPDATE model_version SET status = 'ACTIVE', activated_at = :now, activated_by_user_id = :by, retired_at = NULL
                                WHERE id = :id AND status IN ('REGISTERED', 'RETIRED')
                                """).param("now", now).param("by", actorUserId).param("id", modelVersionId).update();
                if (n != 1) {
                    throw new ApiException(ErrorCode.MODEL_NOT_ACTIVATABLE, "The model cannot be activated in its current state.");
                }
                Map<String, Object> details = new LinkedHashMap<>();
                previous.ifPresent(p -> details.put("fromVersion", p));
                details.put("toVersion", target.version());
                audit.record(AuditEntry.user(null, actorUserId, "MODEL_VERSION", modelVersionId, "MODEL_ACTIVATED").details(details));
            });
        } catch (DuplicateKeyException e) { // concurrent activation lost the race on UX_model_version_one_active
            throw new ApiException(ErrorCode.MODEL_NOT_ACTIVATABLE, "Another model was activated concurrently.");
        }
        return byId(modelVersionId).orElseThrow();
    }

    public ModelVersionView retire(UUID actorUserId, UUID modelVersionId) {
        ModelVersionView target = byId(modelVersionId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The model was not found."));
        tx.executeWithoutResult(s -> {
            int n = jdbc.sql("UPDATE model_version SET status = 'RETIRED', retired_at = :now WHERE id = :id AND status = 'REGISTERED'")
                    .param("now", Wire.utc(clock)).param("id", modelVersionId).update();
            if (n != 1) {
                throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only a REGISTERED model can be retired; activate another model to retire the active one.");
            }
            audit.record(AuditEntry.user(null, actorUserId, "MODEL_VERSION", modelVersionId, "MODEL_RETIRED")
                    .after(Map.of("version", target.version(), "status", "RETIRED")));
        });
        return byId(modelVersionId).orElseThrow();
    }

    /** Verification used by activate and by reassessment onto a REGISTERED version. */
    public void verifyOrThrow(ModelVersionView m) {
        try {
            verifier.verify(m.version(), m.sha256());
        } catch (ModelVerifier.VerificationFailed e) {
            throw new ApiException(ErrorCode.MODEL_VERIFICATION_FAILED, "The ML service could not verify the model artifact: " + e.getMessage());
        }
    }

    public Optional<ModelVersionView> active() {
        return jdbc.sql("SELECT " + COLS + " FROM model_version WHERE status = 'ACTIVE'").query(ModelRegistryService::map).optional();
    }

    public Optional<ModelVersionView> byId(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM model_version WHERE id = :id").param("id", id).query(ModelRegistryService::map).optional();
    }

    public Optional<ModelVersionView> byVersion(String version) {
        return jdbc.sql("SELECT " + COLS + " FROM model_version WHERE version = :v").param("v", version).query(ModelRegistryService::map).optional();
    }

    public List<ModelVersionView> list(String status) {
        return jdbc.sql("SELECT " + COLS + " FROM model_version WHERE (:s IS NULL OR status = :s) ORDER BY registered_at DESC, version")
                .param("s", status).query(ModelRegistryService::map).list();
    }

    private static ModelVersionView map(ResultSet rs, int n) throws SQLException {
        return new ModelVersionView(Rows.uuid(rs, "id"), rs.getString("version"), rs.getString("algorithm"), rs.getString("sha256"),
                rs.getString("artifact_uri"), rs.getString("feature_schema_version"), rs.getBigDecimal("threshold"),
                rs.getString("status"), rs.getString("metadata_json"), Rows.ts(rs, "registered_at"), Rows.ts(rs, "activated_at"),
                Rows.ts(rs, "retired_at"));
    }

    private static void validate(RegisterModelCommand c) {
        if (c.version() == null || !VERSION.matcher(c.version()).matches()) {
            throw invalid("version", "must match (zbase|iforest|hgb)-YYYY.M.N");
        }
        if (c.sha256() == null || !SHA.matcher(c.sha256()).matches()) {
            throw invalid("sha256", "must be 64 lowercase hex characters");
        }
        if (c.threshold() == null || c.threshold().signum() <= 0 || c.threshold().compareTo(BigDecimal.ONE) >= 0) {
            throw invalid("threshold", "must be in (0,1)");
        }
        if (!SUPPORTED_FEATURE_SCHEMA.equals(c.featureSchemaVersion())) {
            throw invalid("featureSchemaVersion", "unsupported, supported: " + SUPPORTED_FEATURE_SCHEMA);
        }
        if (c.artifactUri() == null || c.artifactUri().isBlank() || c.artifactUri().length() > 500) {
            throw invalid("artifactUri", "required, at most 500 characters");
        }
        JsonNode m = c.metadata();
        if (m == null || !m.isObject()) {
            throw invalid("metadata", "must be the metadata.json object");
        }
        if (!"sgm-1".equals(m.path("artifactFormat").asText())) {
            throw invalid("metadata.artifactFormat", "must be sgm-1");
        }
        if (!c.version().equals(m.path("modelVersion").asText())) {
            throw invalid("metadata.modelVersion", "must equal version");
        }
        if (!c.sha256().equals(m.path("modelSha256").asText())) {
            throw invalid("metadata.modelSha256", "must equal sha256");
        }
        if (!c.featureSchemaVersion().equals(m.path("featureSchemaVersion").asText())) {
            throw invalid("metadata.featureSchemaVersion", "must equal featureSchemaVersion");
        }
        if (!m.path("threshold").isNumber() || c.threshold().subtract(m.path("threshold").decimalValue()).abs().compareTo(new BigDecimal("0.000001")) > 0) {
            throw invalid("metadata.threshold", "must equal threshold (6 decimal places)");
        }
    }

    private static ApiException invalid(String field, String msg) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid model registration.",
                List.of(new ApiException.FieldError(field, "INVALID", msg)), Map.of());
    }
}
