package ai.spendguard.support;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.PasswordHasher;
import ai.spendguard.shared.id.UuidV7IdGenerator;
import ai.spendguard.shared.security.AppRole;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Provisions tenants, users and memberships directly in the database (fast, independent of the code under test) and logs users in
 * through the real HTTP API. Built by {@link ApiIntegrationTest}; later phases add their own seeding methods here.
 *
 * <pre>
 * TenantFx acme = fx.tenant();                                   // ACTIVE tenant, grades STAFF/MANAGER/EXECUTIVE, categories
 * UserFx admin  = fx.member(acme, AppRole.TENANT_ADMIN);         // ACTIVE membership with roles, known password
 * ApiClient c   = fx.login(admin);                               // real session cookie + CSRF, ready to call the API
 * c.get(fx.path(acme, "/memberships"));                          // /api/v1/tenants/{id}/memberships
 * </pre>
 */
public final class TestFixtures {

    /** Satisfies the password policy for any generated email / display name. */
    public static final String PASSWORD = "Plum-Ladder-Quartz-8472";

    public record TenantFx(UUID id, String slug) {}

    public record UserFx(UUID userId, UUID membershipId, String email, String password, TenantFx tenant) {}

    private final JdbcClient jdbc;
    private final PasswordHasher hasher;
    private final String baseUrl;
    private final UuidV7IdGenerator ids = new UuidV7IdGenerator(Clock.systemUTC());

    public TestFixtures(JdbcClient jdbc, PasswordHasher hasher, String baseUrl) {
        this.jdbc = jdbc;
        this.hasher = hasher;
        this.baseUrl = baseUrl;
    }

    public UUID id() {
        return ids.newId();
    }

    public static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    public static String randomSuffix() {
        return Long.toHexString(ThreadLocalRandom.current().nextLong() & 0xFFFFFFFFFFL);
    }

    public ApiClient anonymous() {
        return new ApiClient(baseUrl);
    }

    public String path(TenantFx t, String suffix) {
        return "/api/v1/tenants/" + t.id() + suffix;
    }

    public TenantFx tenant() {
        UUID id = id();
        String slug = "t-" + randomSuffix();
        jdbc.sql("""
                INSERT INTO tenant (id, slug, display_name, status, default_currency, time_zone, status_changed_at)
                VALUES (:id, :slug, N'Test tenant', 'ACTIVE', 'CAD', 'America/Toronto', :now)""")
                .param("id", id).param("slug", slug).param("now", nowUtc()).update();
        int o = 1;
        for (String g : new String[]{"STAFF", "MANAGER", "EXECUTIVE"}) {
            jdbc.sql("INSERT INTO employee_role (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :c, :o)")
                    .param("t", id).param("c", g).param("o", o++).update();
        }
        jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, 'HOTEL', N'Hotel', 1)")
                .param("t", id).update();
        return new TenantFx(id, slug);
    }

    /** A user account (no membership) with the shared test password. */
    public UserFx user() {
        UUID id = id();
        String email = "u" + randomSuffix() + "@example.test";
        jdbc.sql("""
                INSERT INTO user_account (id, email, email_normalized, display_name, password_hash, password_changed_at)
                VALUES (:id, :email, :email, N'Synthetic User', :hash, :now)""")
                .param("id", id).param("email", email).param("hash", hasher.encode(PASSWORD)).param("now", nowUtc()).update();
        return new UserFx(id, null, email, PASSWORD, null);
    }

    /** A user with an ACTIVE membership holding the given roles in the tenant. */
    public UserFx member(TenantFx tenant, AppRole... roles) {
        UserFx u = user();
        return addMembership(tenant, u, roles);
    }

    /** Adds (another) ACTIVE membership for an existing user, e.g. to test multi-tenant users. */
    public UserFx addMembership(TenantFx tenant, UserFx user, AppRole... roles) {
        UUID mid = id();
        jdbc.sql("""
                INSERT INTO membership (id, tenant_id, user_id, employee_role_code, status, version)
                VALUES (:id, :t, :u, 'STAFF', 'ACTIVE', 0)""")
                .param("id", mid).param("t", tenant.id()).param("u", user.userId()).update();
        Arrays.stream(roles).forEach(r -> jdbc.sql("""
                INSERT INTO membership_role (tenant_id, membership_id, role, granted_at, granted_by_user_id)
                VALUES (:t, :m, :r, :now, :u)""")
                .param("t", tenant.id()).param("m", mid).param("r", r.name()).param("now", nowUtc()).param("u", user.userId()).update());
        return new UserFx(user.userId(), mid, user.email(), user.password(), tenant);
    }

    public UserFx platformAdmin() {
        UserFx u = user();
        jdbc.sql("UPDATE user_account SET is_platform_admin = 1 WHERE id = :id").param("id", u.userId()).update();
        return u;
    }

    /** Logs in over HTTP (CSRF primed, session cookie set) and asserts success. */
    public ApiClient login(UserFx u) {
        ApiClient c = anonymous();
        ApiClient.Response r = c.login(u.email(), u.password());
        assertThat(r.status()).as("login of %s: %s", u.email(), r.raw()).isEqualTo(200);
        return c;
    }

    /** Platform admin suspends the tenant through the API (reads the current version first). */
    public ApiClient.Response suspend(ApiClient platformAdmin, TenantFx t) {
        String v = platformAdmin.get("/api/v1/platform/tenants/" + t.id()).json("version");
        return platformAdmin.post("/api/v1/platform/tenants/" + t.id() + "/suspend", java.util.Map.of("reason", "test", "expectedVersion", v));
    }

    public ApiClient.Response activate(ApiClient platformAdmin, TenantFx t) {
        String v = platformAdmin.get("/api/v1/platform/tenants/" + t.id()).json("version");
        return platformAdmin.post("/api/v1/platform/tenants/" + t.id() + "/activate", java.util.Map.of("expectedVersion", v));
    }

    /** Tenant admin issues an invitation through the API; the response carries the one-time token at invitation.token. */
    public ApiClient.Response invite(ApiClient tenantAdmin, TenantFx t, String email, String... roles) {
        return tenantAdmin.post(path(t, "/invitations"), java.util.Map.of("email", email, "displayName", "Invited Person",
                "employeeRole", "STAFF", "roles", java.util.List.of(roles)));
    }

    public static String newEmail() {
        return "inv" + randomSuffix() + "@example.test";
    }

    /** Current membership version as the API reports it (opaque string to clients; a number here). */
    public String membershipVersion(UUID tenantId, UUID membershipId) {
        return jdbc.sql("SELECT CAST(version AS VARCHAR(20)) FROM membership WHERE tenant_id = :t AND id = :m")
                .param("t", tenantId).param("m", membershipId).query(String.class).single();
    }
}
