package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Authentication, session, CSRF and lockout: SEC-AUTH-01..09, SEC-CSRF-01/02, SEC-ENUM-01. */
class AuthSessionIT extends ApiIntegrationTest {

    @Test
    void loginReturnsMeWithMembershipsRolesTenantTimeZoneAndCurrency() {
        TenantFx t = fx.tenant();
        UserFx u = fx.member(t, AppRole.EMPLOYEE, AppRole.REVIEWER);
        ApiClient c = anonymous();
        Response r = c.login(u.email(), u.password());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json("user", "email")).isEqualTo(u.email());
        assertThat(r.node("user", "isPlatformAdmin").asBoolean()).isFalse();
        assertThat(r.node("memberships")).hasSize(1);
        var m = r.node("memberships").get(0);
        assertThat(m.get("tenantId").asText()).isEqualTo(t.id().toString());
        assertThat(m.get("tenantStatus").asText()).isEqualTo("ACTIVE");
        assertThat(m.get("timeZone").asText()).isEqualTo("America/Toronto");
        assertThat(m.get("defaultCurrency").asText()).isEqualTo("CAD");
        assertThat(m.get("tenant").get("timeZone").asText()).isEqualTo("America/Toronto");
        assertThat(m.get("roles")).extracting(n -> n.asText()).containsExactlyInAnyOrder("EMPLOYEE", "REVIEWER");
        assertThat(c.get("/api/v1/me").status()).isEqualTo(200);
        Response tm = c.get(fx.path(t, "/me"));
        assertThat(tm.status()).isEqualTo(200);
        assertThat(tm.node("permissions")).extracting(n -> n.asText()).contains("REVIEW_DECIDE", "EXPENSE_CREATE").doesNotContain("POLICY_MANAGE");
    }

    @Test
    void unauthenticatedRequestsAreRejectedWithProblemJson_SEC_AUTH_01() {
        ApiClient c = anonymous();
        TenantFx t = fx.tenant();
        for (String path : List.of("/api/v1/me", "/api/v1/tenants/" + t.id(), "/api/v1/tenants/" + t.id() + "/memberships",
                "/api/v1/tenants/" + t.id() + "/org-units", "/api/v1/tenants/" + t.id() + "/audit-events", "/api/v1/platform/tenants",
                "/api/v1/platform/admins", "/api/v1/tenants/" + t.id() + "/employee-roles")) {
            Response r = c.get(path);
            assertThat(r.status()).as(path).isEqualTo(401);
            assertThat(r.code()).as(path).isEqualTo("AUTHENTICATION_REQUIRED");
        }
        c.csrf();
        assertThat(c.post("/api/v1/me/password", Map.of("currentPassword", "x", "newPassword", "y")).status()).isEqualTo(401);
    }

    @Test
    void csrfTokenIsRequiredOnEveryMutatingCall_SEC_CSRF_01_02() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient c = fx.login(u);
        Response none = c.postNoCsrf("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", "Another-Phrase-91827"));
        assertThat(none.status()).isEqualTo(403);
        assertThat(none.code()).isEqualTo("CSRF_TOKEN_INVALID");
        // the token of another browser session is not valid here
        ApiClient other = fx.login(fx.member(fx.tenant(), AppRole.EMPLOYEE));
        Response wrong = c.postWithCsrf("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", "Another-Phrase-91827"),
                other.cookie(ApiClient.CSRF_COOKIE));
        assertThat(wrong.status()).isEqualTo(403);
        assertThat(wrong.code()).isEqualTo("CSRF_TOKEN_INVALID");
        assertThat(anonymous().postNoCsrf("/api/v1/auth/login", Map.of("email", u.email(), "password", u.password())).status()).isEqualTo(403);
        assertThat(c.get("/api/v1/me").status()).isEqualTo(200); // GET needs no token
    }

    @Test
    void sessionCookieFlagsAndFixationProtection_SEC_AUTH_07_08() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient c = anonymous();
        Response first = c.login(u.email(), u.password());
        String s1 = c.cookie(ApiClient.SESSION_COOKIE);
        String setCookie = first.headers().get("Set-Cookie").stream().filter(h -> h.startsWith("SG_SESSION=")).findFirst().orElseThrow();
        assertThat(setCookie).contains("HttpOnly").containsIgnoringCase("SameSite=Strict").contains("Path=/").doesNotContain("Domain=");
        assertThat(setCookie).doesNotContain("Max-Age").doesNotContain("Expires"); // session cookie
        String xsrf = first.headers().get("Set-Cookie").stream().filter(h -> h.startsWith("XSRF-TOKEN=")).reduce((a, b) -> b).orElseThrow();
        assertThat(xsrf).containsIgnoringCase("SameSite=Strict").doesNotContain("HttpOnly");
        // logging in again from the same browser gives a different session id; the old one is dead
        ApiClient old = c.copy();
        assertThat(c.login(u.email(), u.password()).status()).isEqualTo(200);
        assertThat(c.cookie(ApiClient.SESSION_COOKIE)).isNotEqualTo(s1);
        assertThat(old.get("/api/v1/me").status()).isEqualTo(401);
        // a session id chosen by the attacker is never adopted
        ApiClient attacker = anonymous();
        attacker.setCookie(ApiClient.SESSION_COOKIE, "attacker-chosen-session-id");
        attacker.login(u.email(), u.password());
        assertThat(attacker.cookie(ApiClient.SESSION_COOKIE)).isNotEqualTo("attacker-chosen-session-id");
    }

    @Test
    void logoutIsServerSideIdempotentAndTheCookieIsDead_SEC_AUTH_03() {
        ApiClient c = fx.login(fx.member(fx.tenant(), AppRole.EMPLOYEE));
        ApiClient stolen = c.copy();
        assertThat(c.post("/api/v1/auth/logout", null).status()).isEqualTo(204);
        assertThat(stolen.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(c.get("/api/v1/me").status()).isEqualTo(401);
        c.csrf();
        assertThat(c.post("/api/v1/auth/logout", null).status()).isEqualTo(204); // idempotent
    }

    @Test
    void idleAndAbsoluteSessionTimeoutsGive401SessionExpired_SEC_AUTH_02() throws Exception {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient idle = fx.login(u);
        long old = System.currentTimeMillis() - 31 * 60_000L;
        jdbc.sql("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME = :t WHERE PRINCIPAL_NAME = :u").param("t", old).param("u", u.userId().toString()).update();
        Response r = idle.get("/api/v1/me");
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.code()).isEqualTo("SESSION_EXPIRED");

        ApiClient absolute = fx.login(u);
        assertThat(absolute.get("/api/v1/me").status()).isEqualTo(200);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(System.currentTimeMillis() - 9 * 3_600_000L); // logged in 9 h ago, but active just now
        }
        jdbc.sql("""
                UPDATE a SET ATTRIBUTE_BYTES = :b FROM SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID
                WHERE s.PRINCIPAL_NAME = :u AND a.ATTRIBUTE_NAME = 'sg.loginAt'""").param("b", bytes.toByteArray()).param("u", u.userId().toString()).update();
        Response expired = absolute.get("/api/v1/me");
        assertThat(expired.status()).isEqualTo(401);
        assertThat(expired.code()).isEqualTo("SESSION_EXPIRED");
    }

    @Test
    void fiveWrongPasswordsLockTheIdentityAndTheCorrectPasswordStaysBlocked_SEC_AUTH_04() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient c = anonymous();
        for (int i = 0; i < 5; i++) {
            assertThat(c.login(u.email(), "Wrong-Password-" + i + "-xyz").status()).isEqualTo(401);
        }
        Response sixth = c.login(u.email(), "Wrong-Password-6-xyz");
        assertThat(sixth.status()).isEqualTo(429);
        assertThat(sixth.code()).isEqualTo("LOGIN_RATE_LIMITED");
        assertThat(Integer.parseInt(sixth.header("Retry-After"))).isBetween(1, 60);
        assertThat(c.login(u.email(), u.password()).status()).as("correct password while locked").isEqualTo(429);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE action = 'LOGIN_THROTTLED' AND outcome = 'DENIED' AND resource_id = :u")
                .param("u", u.userId()).query(Integer.class).single()).isEqualTo(1);
        // the window ends: the lock is time-boxed, not permanent
        jdbc.sql("UPDATE login_attempt SET attempted_at = DATEADD(MINUTE, -2, attempted_at) WHERE email_hash = :h")
                .param("h", ai.spendguard.identity.auth.Tokens.sha256Hex(u.email())).update();
        assertThat(c.login(u.email(), u.password()).status()).isEqualTo(200);
    }

    @Test
    void unknownEmailAndWrongPasswordAreIndistinguishableAndCountedAlike_SEC_AUTH_05() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient c = anonymous();
        Response unknown = c.login("nobody-" + TestFixtures.randomSuffix() + "@example.test", "Whatever-Password-123");
        Response wrong = c.login(u.email(), "Whatever-Password-123");
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown.code()).isEqualTo(wrong.code()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(unknown.node("detail")).isEqualTo(wrong.node("detail"));
        // a nonexistent email is throttled exactly like an existing one
        String ghost = "ghost-" + TestFixtures.randomSuffix() + "@example.test";
        for (int i = 0; i < 5; i++) {
            c.login(ghost, "Whatever-Password-" + i);
        }
        assertThat(c.login(ghost, "Whatever-Password-9").status()).isEqualTo(429);
    }

    @Test
    void passwordChangeEnforcesPolicyReuseAndRevokesOtherSessions_SEC_AUTH_06_09_INV_16() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient a = fx.login(u);
        ApiClient b = fx.login(u);
        String before = a.cookie(ApiClient.SESSION_COOKIE);
        Response weak = a.post("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", "short"));
        assertThat(weak.status()).isEqualTo(422);
        assertThat(weak.node("errors").get(0).get("code").asText()).isEqualTo("TOO_SHORT");
        assertThat(a.post("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", "Password12345")).node("errors")
                .get(0).get("code").asText()).isEqualTo("WEAK_PASSWORD");
        assertThat(a.post("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", u.password())).node("errors")
                .get(0).get("code").asText()).isEqualTo("PASSWORD_REUSED");
        assertThat(a.post("/api/v1/me/password", Map.of("currentPassword", "Not-My-Password-123", "newPassword", "Brand-New-Phrase-7731"))
                .status()).isEqualTo(401);
        assertThat(a.post("/api/v1/me/password", Map.of("currentPassword", u.password(), "newPassword", "Brand-New-Phrase-7731")).status())
                .isEqualTo(204);
        assertThat(b.get("/api/v1/me").status()).as("other session revoked").isEqualTo(401);
        assertThat(a.get("/api/v1/me").status()).as("current session continues").isEqualTo(200);
        assertThat(a.cookie(ApiClient.SESSION_COOKIE)).as("current session id rotated").isNotEqualTo(before);
        assertThat(anonymous().login(u.email(), u.password()).status()).isEqualTo(401);
        assertThat(anonymous().login(u.email(), "Brand-New-Phrase-7731").status()).isEqualTo(200);
        // the previous password is now in the history
        Response reuse = a.post("/api/v1/me/password", Map.of("currentPassword", "Brand-New-Phrase-7731", "newPassword", u.password()));
        assertThat(reuse.node("errors").get(0).get("code").asText()).isEqualTo("PASSWORD_REUSED");
    }

    @Test
    void storedHashIsArgon2idAndRehashedWhenParametersChange_SEC_AUTH_10() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        String hash = jdbc.sql("SELECT password_hash FROM user_account WHERE id = :id").param("id", u.userId()).query(String.class).single();
        assertThat(hash).startsWith("{argon2id}$argon2id$v=19$m=1024,t=1,p=1$");
        // simulate a hash made with old parameters: the next successful login upgrades it
        jdbc.sql("UPDATE user_account SET password_hash = :h WHERE id = :id").param("id", u.userId())
                .param("h", "{argon2id}" + new org.springframework.security.crypto.argon2.Argon2PasswordEncoder(16, 32, 1, 2048, 1).encode(u.password())).update();
        assertThat(anonymous().login(u.email(), u.password()).status()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT password_hash FROM user_account WHERE id = :id").param("id", u.userId()).query(String.class).single())
                .contains("m=1024,t=1,p=1");
    }

    @Test
    void disabledAccountIsCutOffAtOnceAndCannotLogIn() {
        UserFx u = fx.member(fx.tenant(), AppRole.EMPLOYEE);
        ApiClient c = fx.login(u);
        jdbc.sql("UPDATE user_account SET is_enabled = 0 WHERE id = :id").param("id", u.userId()).update();
        assertThat(c.get("/api/v1/me").status()).isEqualTo(401);
        assertThat(anonymous().login(u.email(), u.password()).code()).isEqualTo("INVALID_CREDENTIALS");
    }
}
