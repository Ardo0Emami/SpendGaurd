package ai.spendguard.modelregistry;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.MlIntegrationTest;
import ai.spendguard.assessment.MlStub;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/** Registry lifecycle and platform/tenant endpoints (08 5.2, 10 3.2/3.10). */
class ModelRegistryIT extends MlIntegrationTest {

    private static final ObjectMapper M = new ObjectMapper();

    /** The trained artifact's real metadata.json (test resource), re-labelled with a fresh version and sha so tests never collide. */
    public static ObjectNode registerBody() {
        try (var in = ModelRegistryIT.class.getResourceAsStream("/hgb-2026.11.1.metadata.json")) {
            ObjectNode meta = (ObjectNode) M.readTree(in);
            String version = "hgb-2027." + ThreadLocalRandom.current().nextInt(1, 13) + "." + ThreadLocalRandom.current().nextInt(1, 1000);
            String sha = String.format("%064x", new java.math.BigInteger(256, ThreadLocalRandom.current()));
            meta.put("modelVersion", version);
            meta.put("modelSha256", sha);
            ObjectNode body = M.createObjectNode();
            body.put("version", version);
            body.put("sha256", sha);
            body.put("threshold", meta.get("threshold").decimalValue().setScale(6, java.math.RoundingMode.HALF_EVEN));
            body.put("featureSchemaVersion", meta.get("featureSchemaVersion").asText());
            body.put("artifactUri", "models/" + version);
            body.set("metadata", meta);
            return body;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private ApiClient admin() {
        return fx.login(fx.platformAdmin());
    }

    private String register(ApiClient admin) {
        Response r = admin.post("/api/v1/platform/models", registerBody());
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.json("id");
    }

    private void verifyOk() {
        STUB.reset(r -> MlStub.Resp.json(200, "{\"status\":\"OK\"}"));
    }

    private long activeCount() {
        return count("SELECT COUNT(*) FROM model_version WHERE status = 'ACTIVE'");
    }

    @Test
    void registerValidatesAndStoresMetadata() {
        ApiClient admin = admin();
        ObjectNode body = registerBody();
        Response r = admin.post("/api/v1/platform/models", body);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("REGISTERED");
        assertThat(r.json("sha256")).isEqualTo(body.get("sha256").asText());
        assertThat(r.node("metadata", "referenceDistribution", "n").asInt()).isEqualTo(3600);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'MODEL_REGISTERED'", java.util.UUID.fromString(r.json("id")))).isEqualTo(1);
        assertThat(admin.post("/api/v1/platform/models", body).code()).isEqualTo("DUPLICATE_RESOURCE");

        ObjectNode badSha = registerBody();
        badSha.put("sha256", "XYZ");
        assertThat(admin.post("/api/v1/platform/models", badSha).code()).isEqualTo("VALIDATION_FAILED");
        ObjectNode mismatch = registerBody();
        mismatch.put("sha256", "a".repeat(64)); // differs from metadata.modelSha256
        assertThat(admin.post("/api/v1/platform/models", mismatch).code()).isEqualTo("VALIDATION_FAILED");
        ObjectNode thr = registerBody();
        thr.put("threshold", 1.5);
        assertThat(admin.post("/api/v1/platform/models", thr).code()).isEqualTo("VALIDATION_FAILED");
        ObjectNode fs = registerBody();
        fs.put("featureSchemaVersion", "fs-v2");
        assertThat(admin.post("/api/v1/platform/models", fs).code()).isEqualTo("VALIDATION_FAILED");
        ObjectNode ver = registerBody();
        ver.put("version", "../../etc");
        assertThat(admin.post("/api/v1/platform/models", ver).code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void permissionsAndTenantView() {
        ApiClient admin = admin();
        String id = register(admin);
        var t = fx.tenant();
        ApiClient tenantAdmin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        assertThat(tenantAdmin.get("/api/v1/platform/models").status()).isGreaterThanOrEqualTo(400);
        assertThat(tenantAdmin.post("/api/v1/platform/models", registerBody()).status()).isGreaterThanOrEqualTo(400);
        // tenant read: MODEL_VIEW roles see the registry without artifact paths; employees do not
        Response view = fx.login(fx.member(t, AppRole.REVIEWER)).get(fx.path(t, "/models"));
        assertThat(view.status()).isEqualTo(200);
        assertThat(view.raw()).contains(id).doesNotContain("artifactUri").doesNotContain("referenceDistribution");
        assertThat(fx.login(fx.member(t, AppRole.EMPLOYEE)).get(fx.path(t, "/models")).status()).isEqualTo(403);
        // platform list with status filter
        Response list = admin.get("/api/v1/platform/models?status=REGISTERED");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.raw()).contains(id);
        assertThat(admin.get("/api/v1/platform/models/" + id).json("version")).startsWith("hgb-");
    }

    @Test
    void activationKeepsExactlyOneActiveAndRetiresThePrevious() {
        ApiClient admin = admin();
        noActiveModel();
        String first = register(admin);
        String second = register(admin);
        verifyOk();
        Response a = admin.post("/api/v1/platform/models/" + first + "/activate", java.util.Map.of());
        assertThat(a.status()).as(a.raw()).isEqualTo(200);
        assertThat(a.json("status")).isEqualTo("ACTIVE");
        assertThat(STUB.requests.get(0).path()).startsWith("/v1/models/hgb-").endsWith("/verify");
        assertThat(STUB.requests.get(0).authorization()).isEqualTo("Bearer " + TOKEN);
        assertThat(activeCount()).isEqualTo(1);
        assertThat(admin.post("/api/v1/platform/models/" + first + "/activate", java.util.Map.of()).code()).isEqualTo("MODEL_NOT_ACTIVATABLE");

        assertThat(admin.post("/api/v1/platform/models/" + second + "/activate", java.util.Map.of()).status()).isEqualTo(200);
        assertThat(activeCount()).isEqualTo(1);
        assertThat(admin.get("/api/v1/platform/models/" + first).json("status")).isEqualTo("RETIRED");
        assertThat(admin.get("/api/v1/platform/models/" + second).json("status")).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'MODEL_ACTIVATED' AND details_json LIKE '%fromVersion%'", java.util.UUID.fromString(second))).isEqualTo(1);
        // a retired model can be re-activated
        assertThat(admin.post("/api/v1/platform/models/" + first + "/activate", java.util.Map.of()).status()).isEqualTo(200);
        assertThat(activeCount()).isEqualTo(1);
        assertThat(registry.active().orElseThrow().id().toString()).isEqualTo(first);
    }

    @Test
    void failedVerificationChangesNothing() {
        ApiClient admin = admin();
        noActiveModel();
        String current = register(admin);
        verifyOk();
        admin.post("/api/v1/platform/models/" + current + "/activate", java.util.Map.of());
        String candidate = register(admin);
        for (var err : List.of(MlStub.Resp.problem(409, "MODEL_HASH_MISMATCH"), MlStub.Resp.problem(404, "MODEL_NOT_FOUND"),
                MlStub.Resp.problem(503, "MODEL_LOAD_FAILED"))) {
            STUB.reset(r -> err);
            Response r = admin.post("/api/v1/platform/models/" + candidate + "/activate", java.util.Map.of());
            assertThat(r.code()).isEqualTo("MODEL_VERIFICATION_FAILED");
        }
        assertThat(admin.get("/api/v1/platform/models/" + current).json("status")).isEqualTo("ACTIVE");
        assertThat(admin.get("/api/v1/platform/models/" + candidate).json("status")).isEqualTo("REGISTERED");
        assertThat(admin.post("/api/v1/platform/models/" + java.util.UUID.randomUUID() + "/activate", java.util.Map.of()).status()).isEqualTo(404);
    }

    @Test
    void retireOnlyRegisteredModels() {
        ApiClient admin = admin();
        noActiveModel();
        String a = register(admin);
        String b = register(admin);
        verifyOk();
        assertThat(admin.post("/api/v1/platform/models/" + a + "/retire", java.util.Map.of()).json("status")).isEqualTo("RETIRED");
        admin.post("/api/v1/platform/models/" + b + "/activate", java.util.Map.of());
        assertThat(admin.post("/api/v1/platform/models/" + b + "/retire", java.util.Map.of()).code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(activeCount()).isEqualTo(1);
    }

    @Test
    void concurrentActivationsLeaveExactlyOneActive() throws Exception {
        ApiClient admin = admin();
        noActiveModel();
        verifyOk();
        for (int round = 0; round < 3; round++) {
            String a = register(admin);
            String b = register(admin);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<Future<Response>> fs = new ArrayList<>();
            for (String id : List.of(a, b)) {
                ApiClient c = admin.copy();
                fs.add(pool.submit(() -> c.post("/api/v1/platform/models/" + id + "/activate", java.util.Map.of())));
            }
            for (Future<Response> f : fs) {
                int s = f.get().status();
                assertThat(s).as(f.get().raw()).isIn(200, 409);
            }
            pool.shutdown();
            assertThat(activeCount()).isEqualTo(1);
        }
    }
}
