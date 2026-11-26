package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.PasswordHasher;
import ai.spendguard.identity.auth.Tokens;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.SqlServerSupport;
import ai.spendguard.support.TestDatabase;
import ai.spendguard.support.TestFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import ai.spendguard.support.TestMlPorts;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * First platform administrator over HTTP on a database that starts with no platform admin (C1, 05 section 3.8): SEC-AUTH-11 and
 * SEC-AUTH-12 (20 concurrent bootstraps, RCSI ON), plus the last-platform-admin rule. Own database and Spring context.
 */
@Import(TestMlPorts.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BootstrapApiIT {

    static final String DATABASE = "sg_bootstrap_api";
    static final String SETUP_TOKEN = "setup-token-" + TestFixtures.randomSuffix() + "-for-the-operator";
    static final String ADMIN_EMAIL = "root@example.test";
    static final String PASSWORD = "Quartz-Meadow-Lantern-9034";

    static {
        TestDatabase.bootstrap(DATABASE);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String url = SqlServerSupport.jdbcUrl(DATABASE);
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> "spendguard_app");
        r.add("spring.datasource.password", () -> TestDatabase.APP_PASSWORD);
        r.add("spring.flyway.url", () -> url);
        r.add("spring.flyway.user", () -> "spendguard_owner");
        r.add("spring.flyway.password", () -> TestDatabase.OWNER_PASSWORD);
        r.add("spendguard.bootstrap.email", () -> ADMIN_EMAIL);
        r.add("spendguard.bootstrap.token-sha256", () -> Tokens.sha256Hex(SETUP_TOKEN));
    }

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordHasher hasher;

    private ApiClient client() {
        ApiClient c = new ApiClient("http://localhost:" + port);
        c.csrf();
        return c;
    }

    private Response bootstrap(ApiClient c, String token, String password) {
        return c.post("/api/v1/auth/bootstrap", Map.of("token", token, "displayName", "Root Operator", "password", password));
    }

    @Test
    @Order(1)
    void rcsiIsOnAndWrongTokenOrWeakPasswordCreatesNothing_SEC_AUTH_11() {
        assertThat(jdbc.sql("SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = DB_NAME()").query(Integer.class).single()).isEqualTo(1);
        ApiClient c = client();
        Response wrong = bootstrap(c, "not-the-token", PASSWORD);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.code()).isEqualTo("INVALID_TOKEN");
        Response weak = bootstrap(c, SETUP_TOKEN, "Password12345");
        assertThat(weak.status()).isEqualTo(422);
        assertThat(weak.node("errors").get(0).get("code").asText()).isEqualTo("WEAK_PASSWORD");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account").query(Integer.class).single()).isZero();
    }

    @Test
    @Order(2)
    void twentyConcurrentBootstrapsCreateExactlyOneAdminAndOneAuditEvent_SEC_AUTH_12() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<ApiClient> clients = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                clients.add(client());
            }
            CountDownLatch go = new CountDownLatch(1);
            List<CompletableFuture<Response>> fs = new ArrayList<>();
            for (ApiClient c : clients) {
                fs.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return bootstrap(c, SETUP_TOKEN, PASSWORD);
                }, pool));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            Response created = null;
            for (CompletableFuture<Response> f : fs) {
                Response r = f.get();
                statuses.add(r.status());
                if (r.status() == 201) {
                    created = r;
                }
            }
            assertThat(statuses.stream().filter(s -> s == 201)).as("statuses " + statuses).hasSize(1);
            assertThat(statuses.stream().filter(s -> s == 404)).as("statuses " + statuses).hasSize(19);
            assertThat(created.json("email")).isEqualTo(ADMIN_EMAIL);
            assertThat(created.node("isPlatformAdmin").asBoolean()).isTrue();
            assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1").query(Integer.class).single()).isOne();
            assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'PLATFORM_BOOTSTRAPPED'").query(Integer.class).single()).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(3)
    void theEndpointIsClosedForeverAfterTheFirstAdminAndTheAdminCanLogIn() {
        ApiClient c = client();
        assertThat(bootstrap(c, SETUP_TOKEN, PASSWORD).status()).isEqualTo(404);
        assertThat(bootstrap(c, "not-the-token", PASSWORD).status()).isEqualTo(404);
        ApiClient admin = new ApiClient("http://localhost:" + port);
        Response login = admin.login(ADMIN_EMAIL, PASSWORD);
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.node("user").get("isPlatformAdmin").asBoolean()).isTrue();
        assertThat(admin.get("/api/v1/platform/tenants").status()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void theLastPlatformAdminCannotBeRemovedAndConcurrentMutualRemovalLeavesOne_LAST_PLATFORM_ADMIN() throws Exception {
        ApiClient root = new ApiClient("http://localhost:" + port);
        root.login(ADMIN_EMAIL, PASSWORD);
        UUID rootId = jdbc.sql("SELECT id FROM user_account WHERE is_platform_admin = 1").query((rs, i) -> UUID.fromString(rs.getString(1))).single();
        Response last = root.delete("/api/v1/platform/admins/" + rootId);
        assertThat(last.status()).isEqualTo(409);
        assertThat(last.code()).isEqualTo("LAST_PLATFORM_ADMIN");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'PLATFORM_ADMIN_REMOVED' AND outcome = 'CONFLICT'").query(Integer.class).single()).isOne();

        // a second admin, credential-setup token redeemed, can log in; then both try to remove each other at once
        String email = "second@example.test";
        Response created = root.post("/api/v1/platform/admins", Map.of("email", email, "displayName", "Second Admin"));
        assertThat(created.status()).isEqualTo(201);
        ApiClient setup = client();
        assertThat(setup.post("/api/v1/auth/credential-reset/redeem", Map.of("token", created.json("credentialSetup", "token"), "newPassword", PASSWORD + "x")).status())
                .isEqualTo(204);
        ApiClient second = new ApiClient("http://localhost:" + port);
        assertThat(second.login(email, PASSWORD + "x").status()).isEqualTo(200);
        UUID secondId = UUID.fromString(created.json("userId"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            CompletableFuture<Response> a = CompletableFuture.supplyAsync(() -> after(go, () -> root.delete("/api/v1/platform/admins/" + secondId)), pool);
            CompletableFuture<Response> b = CompletableFuture.supplyAsync(() -> after(go, () -> second.delete("/api/v1/platform/admins/" + rootId)), pool);
            go.countDown();
            List<Integer> statuses = List.of(a.get().status(), b.get().status());
            assertThat(statuses.stream().filter(s -> s == 204)).as("statuses " + statuses).hasSize(1);
            assertThat(statuses.stream().filter(s -> s == 409 || s == 403)).as("statuses " + statuses).hasSize(1);
            assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1").query(Integer.class).single()).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    private static Response after(CountDownLatch go, java.util.function.Supplier<Response> call) {
        try {
            go.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return call.get();
    }
}
