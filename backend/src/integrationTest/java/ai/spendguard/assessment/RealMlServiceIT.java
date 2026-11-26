package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.spendguard.assessment.ml.MlClient;
import ai.spendguard.support.ApiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * The Core API against the REAL Python ML service (local image {@code spendguard/ml-service:dev}) with the trained, git-ignored
 * artifact bind-mounted read-only. Skipped (not failed) when the image or the artifact is not available on the machine.
 * Artifact directory: {@code -Dspendguard.ml-artifacts=...} / env ML_ARTIFACTS_DIR / {@code <repo>/ml/artifacts}.
 */
@Tag("real-ml")
class RealMlServiceIT extends MlTestSupport {

    private static final String IMAGE = "spendguard/ml-service:dev";
    private static final String TOKEN = "real-ml-token";
    private static final String VERSION = "hgb-2026.11.1";
    private static final ObjectMapper M = new ObjectMapper();
    private static GenericContainer<?> container;
    private static Path artifacts;

    private static Path artifactsDir() {
        for (String c : new String[]{System.getProperty("spendguard.ml-artifacts"), System.getenv("ML_ARTIFACTS_DIR"),
                System.getProperty("spendguard.repo-root") + "/ml/artifacts", "D:\\Spend_Gaurd\\ml\\artifacts"}) {
            if (c != null && Files.exists(Path.of(c, VERSION, "metadata.json")) && Files.exists(Path.of(c, VERSION, "model.joblib"))) {
                return Path.of(c);
            }
        }
        return null;
    }

    private static synchronized String url() {
        if (container == null && artifacts != null) {
            try {
                container = new GenericContainer<>(IMAGE).withEnv("ML_SERVICE_TOKEN", TOKEN).withEnv("MODEL_DIR", "/models")
                        .withFileSystemBind(artifacts.toAbsolutePath().toString(), "/models", BindMode.READ_ONLY)
                        .withExposedPorts(8000).waitingFor(Wire());
                container.start();
                Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
            } catch (RuntimeException e) {
                container = null;
            }
        }
        return container == null ? "http://127.0.0.1:1" : "http://" + container.getHost() + ":" + container.getMappedPort(8000);
    }

    private static org.testcontainers.containers.wait.strategy.WaitStrategy Wire() {
        return Wait.forHttp("/healthz").forStatusCode(200).withStartupTimeout(java.time.Duration.ofSeconds(90));
    }

    @DynamicPropertySource
    static void realProps(DynamicPropertyRegistry r) {
        artifacts = artifactsDir();
        r.add("spendguard.ml.base-url", RealMlServiceIT::url);
        r.add("spendguard.ml.service-token", () -> TOKEN);
        r.add("spendguard.ml.read-timeout", () -> "PT10S");
        r.add("spendguard.outbox.backoff-base", () -> "PT0S");
        r.add("spendguard.outbox.max-attempts", () -> "3");
    }

    @Autowired MlClient client;

    @BeforeAll
    static void available() {
        artifacts = artifactsDir();
        assumeTrue(artifacts != null, "trained artifact not found (set -Dspendguard.ml-artifacts)");
        url();
        assumeTrue(container != null && container.isRunning(), "docker image " + IMAGE + " not available");
    }

    private ObjectNode realMetadata() throws IOException {
        return (ObjectNode) M.readTree(Files.readString(artifacts.resolve(VERSION).resolve("metadata.json")));
    }

    private UUID registerAndActivateReal() throws IOException {
        var existing = registry.byVersion(VERSION);
        ApiClient admin = fx.login(fx.platformAdmin());
        String id;
        if (existing.isPresent()) {
            id = existing.get().id().toString();
        } else {
            ObjectNode meta = realMetadata();
            ObjectNode body = M.createObjectNode();
            body.put("version", VERSION);
            body.put("sha256", meta.get("modelSha256").asText());
            body.put("threshold", meta.get("threshold").decimalValue().setScale(6, java.math.RoundingMode.HALF_EVEN));
            body.put("featureSchemaVersion", "fs-v1");
            body.put("artifactUri", "models/" + VERSION);
            body.set("metadata", meta);
            var r = admin.post("/api/v1/platform/models", body);
            assertThat(r.status()).as(r.raw()).isEqualTo(201);
            id = r.json("id");
        }
        jdbc.sql("UPDATE model_version SET status = 'RETIRED' WHERE status = 'ACTIVE' AND id <> :id").param("id", UUID.fromString(id)).update();
        var a = admin.post("/api/v1/platform/models/" + id + "/activate", java.util.Map.of()); // real /verify incl. SHA-256 check and smoke score
        if (a.status() == 409 && "MODEL_NOT_ACTIVATABLE".equals(a.code())) { // already active from an earlier run
            return UUID.fromString(id);
        }
        assertThat(a.status()).as(a.raw()).isEqualTo(200);
        return UUID.fromString(id);
    }

    @Test
    void realScoringEndToEndAndEvidenceHashParity() throws Exception {
        UUID modelId = registerAndActivateReal();
        World w = world();
        LocalDate td = LocalDate.of(2026, 10, 13);
        // 40 HOTEL/CAD peers (35 sufficient + others), 8 own rows, then the scored expense
        for (int i = 0; i < 40; i++) {
            var owner = i % 4 == 0 ? w.employee() : fx.member(w.tenant(), ai.spendguard.shared.security.AppRole.EMPLOYEE);
            expense(w.tenant(), owner.membershipId(), "hotel " + (i % 5), (150 + (i * 7) % 90) + ".50", td.minusDays(30 + i), LocalDateTime.of(2026, 8, 1, 9, 0).plusHours(i * 6));
        }
        Exp e = expense(w.tenant(), w.employee().membershipId(), "aurora hotel", "680.00", td, LocalDateTime.of(2026, 10, 14, 15, 3, 22));
        UUID id = schedule(w.tenant(), e);
        assertThat(ml(id).get("model_version_id").toString()).isEqualToIgnoringCase(modelId.toString());
        runUntilTerminal(id);
        var row = ml(id);
        assertThat(row.get("status")).as("error=%s", row.get("error_code")).isEqualTo("SUCCEEDED");
        double score = ((BigDecimal) row.get("score")).doubleValue();
        double threshold = ((BigDecimal) row.get("threshold")).doubleValue();
        assertThat(score).isBetween(0.0, 1.0);
        assertThat(threshold).isCloseTo(0.907110, org.assertj.core.api.Assertions.within(1e-6));
        assertThat(row.get("risk_level")).isEqualTo(score >= threshold ? "ELEVATED" : "LOW");
        JsonNode features = M.readTree((String) row.get("features_json"));
        assertThat(features.size()).isEqualTo(27);
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ? AND outcome = 'SUCCEEDED' AND http_status = 200", id)).isEqualTo(1);

        // canonical-JSON parity: the service hashes the bundle it received; it must equal the hash the Core stored
        var built = bundleBuilder.build(w.tenant().id(), e.revisionId()).orElseThrow();
        String sha = registry.byId(modelId).orElseThrow().sha256();
        MlClient.Result res = client.score("parity", "corr-parity-0001", registry.byId(modelId).orElseThrow().version(), sha, built.json());
        assertThat(res).isInstanceOf(MlClient.Success.class);
        assertThat(((MlClient.Success) res).body().get("evidenceHash").asText()).isEqualTo(built.hash()).isEqualTo(row.get("evidence_hash"));
        // determinism: the same bundle scores identically
        assertThat(((MlClient.Success) res).body().get("score").asDouble()).isCloseTo(score, org.assertj.core.api.Assertions.within(1e-6));
    }

    @Test
    void realInsufficientHistoryIsUnavailableNotAScore() throws Exception {
        registerAndActivateReal();
        World w = world();
        Exp e = expense(w.tenant(), w.employee().membershipId(), "lonely hotel", "90.00", LocalDate.of(2026, 10, 13), LocalDateTime.of(2026, 10, 14, 1, 0));
        UUID id = schedule(w.tenant(), e);
        runUntilTerminal(id);
        assertThat(status(id)).isEqualTo("UNAVAILABLE");
        assertThat(ml(id).get("error_code")).isEqualTo("INSUFFICIENT_HISTORY");
        assertNoScore(id);
    }

    @Test
    void realUnknownModelIsModelNotFound() throws Exception {
        registerAndActivateReal();
        World w = world();
        // registered in the DB with a well-formed version that is absent from the artifact store
        jdbc.sql("UPDATE model_version SET status = 'RETIRED' WHERE status = 'ACTIVE'").update();
        UUID ghost = fx.id();
        jdbc.sql("""
                INSERT INTO model_version (id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold, metadata_json, status, registered_at, activated_at)
                VALUES (:id, :v, 'hgb', :sha, 'models/x', 'fs-v1', 0.9, '{}', 'ACTIVE', SYSUTCDATETIME(), SYSUTCDATETIME())
                """).param("id", ghost).param("v", "hgb-2030.1." + (int) (Math.random() * 900 + 1))
                .param("sha", String.format("%064x", new java.math.BigInteger(256, new java.util.Random()))).update();
        Exp e = expense(w.tenant(), w.employee().membershipId(), "m", "90.00", LocalDate.of(2026, 10, 13), LocalDateTime.of(2026, 10, 14, 1, 0));
        UUID id = schedule(w.tenant(), e);
        assertThat(ml(id).get("model_version_id").toString()).isEqualToIgnoringCase(ghost.toString());
        runUntilTerminal(id);
        assertThat(ml(id).get("error_code")).isEqualTo("MODEL_NOT_FOUND");
        assertThat(status(id)).isEqualTo("UNAVAILABLE");
    }
}
