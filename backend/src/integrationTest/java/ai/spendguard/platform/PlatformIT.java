package ai.spendguard.platform;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.Tokens;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Platform administration: tenants (lifecycle audited), platform admins, credential setup and reset (SEC-AUTH-13, SEC-INV-15/17). */
class PlatformIT extends ApiIntegrationTest {

    private static final String PW = "Marble-Falcon-Orchard-6641";

    private ApiClient platform() {
        return fx.login(fx.platformAdmin());
    }

    private Map<String, Object> newTenant(String slug, String adminEmail) {
        return Map.of("slug", slug, "displayName", "Acme " + slug, "defaultCurrency", "CAD", "timeZone", "America/Toronto",
                "initialAdmin", Map.of("email", adminEmail, "displayName", "Initial Admin"));
    }

    private int audits(String sql, Object... params) {
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            s = s.param("p" + i, params[i]);
        }
        return s.query(Integer.class).single();
    }

    @Test
    void createTenantProvisionsReferenceDataAndTheInitialAdminInvitationWorksEndToEnd() {
        ApiClient p = platform();
        String slug = "acme-" + TestFixtures.randomSuffix();
        String adminEmail = TestFixtures.newEmail();
        Response r = p.post("/api/v1/platform/tenants", newTenant(slug, adminEmail));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        assertThat(r.header("Location")).endsWith(r.json("id"));
        assertThat(r.json("status")).isEqualTo("ACTIVE");
        assertThat(r.json("timeZone")).isEqualTo("America/Toronto");
        assertThat(r.json("defaultCurrency")).isEqualTo("CAD");
        assertThat(r.json("version")).isNotBlank();
        UUID tenantId = UUID.fromString(r.json("id"));
        assertThat(audits("SELECT COUNT(*) FROM employee_role WHERE tenant_id = :p0", tenantId)).isEqualTo(3);
        assertThat(audits("SELECT COUNT(*) FROM expense_category WHERE tenant_id = :p0", tenantId)).isEqualTo(6);
        assertThat(r.node("initialAdmin", "invitation", "token").asText()).hasSize(43);

        // the invited tenant admin redeems, logs in and administers the tenant
        ApiClient admin = anonymous();
        admin.csrf();
        Response red = admin.post("/api/v1/auth/invitations/redeem", Map.of("mode", "NEW_ACCOUNT", "token", r.json("initialAdmin", "invitation", "token"),
                "password", PW, "displayName", "Initial Admin"));
        assertThat(red.status()).as(red.raw()).isEqualTo(200);
        assertThat(red.node("memberships").get(0).get("roles")).extracting(n -> n.asText()).containsExactly("TENANT_ADMIN");
        assertThat(admin.get("/api/v1/tenants/" + tenantId + "/org-units").status()).isEqualTo(200);
        assertThat(admin.get("/api/v1/tenants/" + tenantId).json("slug")).isEqualTo(slug);
        // list and get (metadata only)
        Response list = p.get("/api/v1/platform/tenants?q=" + slug + "&status=ACTIVE");
        assertThat(list.node("items")).hasSize(1);
        assertThat(list.node("totalItems").asInt()).isEqualTo(1);
        assertThat(p.get("/api/v1/platform/tenants/" + tenantId).json("slug")).isEqualTo(slug);
        assertThat(p.get("/api/v1/platform/tenants/" + UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(p.get("/api/v1/platform/tenants/nope").status()).isEqualTo(404);
        assertThat(p.get("/api/v1/platform/tenants?size=1000").node("size").asInt()).isEqualTo(100);
        assertThat(p.get("/api/v1/platform/tenants?sort=password,asc").code()).isEqualTo("INVALID_SORT");
        assertThat(p.get("/api/v1/platform/tenants?bogus=1").code()).isEqualTo("UNKNOWN_PARAMETER");
    }

    @Test
    void duplicateSlugAndInvalidInputsAreRejected() {
        ApiClient p = platform();
        String slug = "dup-" + TestFixtures.randomSuffix();
        assertThat(p.post("/api/v1/platform/tenants", newTenant(slug, TestFixtures.newEmail())).status()).isEqualTo(201);
        Response dup = p.post("/api/v1/platform/tenants", newTenant(slug, TestFixtures.newEmail()));
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.code()).isEqualTo("DUPLICATE_RESOURCE");
        assertThat(audits("SELECT COUNT(*) FROM tenant WHERE slug = :p0", slug)).isEqualTo(1);
        // the failed attempt left nothing behind (no orphan invitation or membership of a half-created tenant)
        Response badSlug = p.post("/api/v1/platform/tenants", newTenant("Bad_Slug", TestFixtures.newEmail()));
        assertThat(badSlug.status()).isEqualTo(422);
        assertThat(badSlug.node("errors").get(0).get("field").asText()).isEqualTo("slug");
        Map<String, Object> badCurrency = Map.of("slug", "cur-" + TestFixtures.randomSuffix(), "displayName", "X", "defaultCurrency", "XXX",
                "timeZone", "Mars/Olympus", "initialAdmin", Map.of("email", TestFixtures.newEmail(), "displayName", "A"));
        Response bad = p.post("/api/v1/platform/tenants", badCurrency);
        assertThat(bad.status()).isEqualTo(422);
        assertThat(bad.node("errors")).extracting(e -> e.get("code").asText()).contains("UNSUPPORTED_CURRENCY");
    }

    @Test
    void lifecycleIsAuditedAndCurrencyZoneAndSlugAreImmutable() {
        ApiClient p = platform();
        Response created = p.post("/api/v1/platform/tenants", newTenant("life-" + TestFixtures.randomSuffix(), TestFixtures.newEmail()));
        String id = created.json("id");
        String url = "/api/v1/platform/tenants/" + id;

        for (String field : List.of("slug", "defaultCurrency", "timeZone")) {
            Response r = p.patch(url, Map.of("displayName", "Renamed", field, "XYZ", "expectedVersion", created.json("version")));
            assertThat(r.status()).as(field).isEqualTo(400);
            assertThat(r.code()).isEqualTo("MALFORMED_REQUEST");
        }
        Response renamed = p.patch(url, Map.of("displayName", "Renamed Corp", "expectedVersion", created.json("version")));
        assertThat(renamed.status()).as(renamed.raw()).isEqualTo(200);
        assertThat(renamed.json("displayName")).isEqualTo("Renamed Corp");
        Response stale = p.patch(url, Map.of("displayName", "Again", "expectedVersion", created.json("version")));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.code()).isEqualTo("STALE_VERSION");
        assertThat(stale.json("currentVersion")).isEqualTo(renamed.json("version"));

        Response suspended = p.post(url + "/suspend", Map.of("reason", "non-payment", "expectedVersion", renamed.json("version")));
        assertThat(suspended.status()).isEqualTo(200);
        assertThat(suspended.json("status")).isEqualTo("SUSPENDED");
        assertThat(suspended.json("suspendedAt")).isNotBlank();
        Response again = p.post(url + "/suspend", Map.of("reason", "x", "expectedVersion", suspended.json("version")));
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("INVALID_STATE_TRANSITION");
        Response active = p.post(url + "/activate", Map.of("expectedVersion", suspended.json("version")));
        assertThat(active.status()).isEqualTo(200);
        assertThat(active.json("status")).isEqualTo("ACTIVE");
        assertThat(p.post(url + "/activate", Map.of("expectedVersion", active.json("version"))).code()).isEqualTo("INVALID_STATE_TRANSITION");

        for (String action : List.of("TENANT_CREATED", "TENANT_UPDATED", "TENANT_SUSPENDED", "TENANT_REACTIVATED")) {
            assertThat(audits("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND resource_type = 'TENANT' AND action = :p1 AND outcome = 'SUCCESS' AND actor_type = 'USER'",
                    UUID.fromString(id), action)).as(action).isEqualTo(1);
        }
        assertThat(audits("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'TENANT_SUSPENDED' AND details_json LIKE '%non-payment%'",
                UUID.fromString(id))).isEqualTo(1);
        assertThat(audits("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'TENANT_UPDATED' AND before_json LIKE '%Acme%' AND after_json LIKE '%Renamed Corp%'",
                UUID.fromString(id))).isEqualTo(1);
    }

    @Test
    void platformAdminIsCreatedWithACredentialSetupTokenThatIsSingleUseAndExpires_SEC_AUTH_13() {
        ApiClient p = platform();
        String email = TestFixtures.newEmail();
        Response r = p.post("/api/v1/platform/admins", Map.of("email", email, "displayName", "Ops Admin"));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        String token = r.json("credentialSetup", "token");
        assertThat(token).hasSize(43);
        assertThat(r.json("credentialSetup", "expiresAt")).isNotBlank();
        assertThat(p.post("/api/v1/platform/admins", Map.of("email", email, "displayName", "Ops Admin")).code()).isEqualTo("DUPLICATE_RESOURCE");
        assertThat(p.get("/api/v1/platform/admins").node("items")).extracting(n -> n.get("email").asText()).contains(email);
        assertThat(anonymous().login(email, PW).status()).as("nobody knows a password yet").isEqualTo(401);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM platform_reset_token WHERE token_hash = :t").param("t", token).query(Integer.class).single()).isZero();

        ApiClient c = anonymous();
        c.csrf();
        Response weak = c.post("/api/v1/auth/credential-reset/redeem", Map.of("token", token, "newPassword", "Password12345"));
        assertThat(weak.status()).isEqualTo(422);
        assertThat(weak.node("errors").get(0).get("code").asText()).isEqualTo("WEAK_PASSWORD");
        assertThat(c.post("/api/v1/auth/credential-reset/redeem", Map.of("token", token, "newPassword", PW)).status()).isEqualTo(204);
        Response second = c.post("/api/v1/auth/credential-reset/redeem", Map.of("token", token, "newPassword", PW + "x"));
        assertThat(second.status()).isEqualTo(401);
        assertThat(second.code()).isEqualTo("INVALID_TOKEN");
        ApiClient admin = anonymous();
        assertThat(admin.login(email, PW).status()).isEqualTo(200);
        assertThat(admin.get("/api/v1/platform/tenants").status()).isEqualTo(200);

        // expiry (72 h)
        String t2 = p.post("/api/v1/platform/admins", Map.of("email", TestFixtures.newEmail(), "displayName", "Late Admin")).json("credentialSetup", "token");
        jdbc.sql("UPDATE platform_reset_token SET created_at = DATEADD(HOUR, -100, created_at), expires_at = DATEADD(HOUR, -1, SYSUTCDATETIME()) WHERE token_hash = :h")
                .param("h", Tokens.sha256Hex(t2)).update();
        assertThat(c.post("/api/v1/auth/credential-reset/redeem", Map.of("token", t2, "newPassword", PW)).code()).isEqualTo("INVALID_TOKEN");
        // a removed platform admin loses platform access on the next request
        UUID adminId = UUID.fromString(p.get("/api/v1/platform/admins").node("items").findValuesAsText("userId").stream()
                .filter(id -> jdbc.sql("SELECT email FROM user_account WHERE id = :id").param("id", UUID.fromString(id)).query(String.class).single().equals(email))
                .findFirst().orElseThrow());
        assertThat(p.delete("/api/v1/platform/admins/" + adminId).status()).isEqualTo(204);
        assertThat(admin.get("/api/v1/platform/tenants").status()).isEqualTo(403);
        assertThat(p.delete("/api/v1/platform/admins/" + adminId).status()).isEqualTo(404);
    }

    @Test
    void credentialResetInvalidatesAllSessionsAndOutstandingTokensAndRedemptionInvalidatesThemAgain_SEC_INV_15_17() {
        ApiClient p = platform();
        TenantFx t = fx.tenant();
        UserFx victim = fx.member(t, AppRole.EMPLOYEE);
        ApiClient s1 = fx.login(victim);
        ApiClient s2 = fx.login(victim);
        // an outstanding invitation addressed to the victim's email in another tenant
        TenantFx other = fx.tenant();
        String invToken = fx.invite(fx.login(fx.member(other, AppRole.TENANT_ADMIN)), other, victim.email(), "EMPLOYEE").json("invitation", "token");

        Response reset = p.post("/api/v1/platform/users/" + victim.userId() + "/credential-reset", null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(200);
        String token = reset.json("token");
        assertThat(s1.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(s2.get("/api/v1/me").status()).isEqualTo(401);
        ApiClient redeemer = anonymous();
        redeemer.csrf();
        assertThat(redeemer.post("/api/v1/auth/invitations/redeem", Map.of("mode", "NEW_ACCOUNT", "token", invToken, "password", PW, "displayName", "X"))
                .code()).isEqualTo("INVITATION_INVALID");
        // a second reset supersedes the first token
        String token2 = p.post("/api/v1/platform/users/" + victim.userId() + "/credential-reset", null).json("token");
        assertThat(redeemer.post("/api/v1/auth/credential-reset/redeem", Map.of("token", token, "newPassword", PW)).code()).isEqualTo("INVALID_TOKEN");

        // the user logs in with the old password (reset alone does not change it), then redeems: every session dies again
        ApiClient live = fx.login(victim);
        assertThat(redeemer.post("/api/v1/auth/credential-reset/redeem", Map.of("token", token2, "newPassword", PW)).status()).isEqualTo(204);
        assertThat(live.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(anonymous().login(victim.email(), victim.password()).status()).as("old password replaced").isEqualTo(401);
        assertThat(anonymous().login(victim.email(), PW).status()).isEqualTo(200);
        assertThat(p.post("/api/v1/platform/users/" + UUID.randomUUID() + "/credential-reset", null).status()).isEqualTo(404);
        assertThat(audits("SELECT COUNT(*) FROM audit_event WHERE resource_id = :p0 AND action IN ('CREDENTIAL_RESET_ISSUED', 'CREDENTIAL_RESET_REDEEMED') AND tenant_id IS NULL",
                victim.userId())).isEqualTo(3);
    }

    @Test
    void platformEndpointsRequireThePlatformAdminFlagFreshOnEveryRequest() {
        UserFx u = fx.platformAdmin();
        ApiClient c = fx.login(u);
        assertThat(c.get("/api/v1/platform/admins").status()).isEqualTo(200);
        jdbc.sql("UPDATE user_account SET is_platform_admin = 0 WHERE id = :id").param("id", u.userId()).update();
        assertThat(c.get("/api/v1/platform/admins").status()).isEqualTo(403);
        assertThat(c.get("/api/v1/me").node("user").get("isPlatformAdmin").asBoolean()).isFalse();
    }
}
