package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** SEC-LOG-01/02/03 and SEC-INV-09: canary passwords, tokens, session and CSRF values and emails never reach logs or audit rows. */
@ExtendWith(OutputCaptureExtension.class)
class LogRedactionIT extends ApiIntegrationTest {

    private static final String CANARY_PASSWORD = "CANARY-SECRET-123-xylophone-77";

    @Test
    void secretsNeverAppearInLogsOrAuditRows(CapturedOutput output) {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        String email = "canary-" + TestFixtures.randomSuffix() + "@example.test";

        // invitation issue + redeem with a canary password
        Response inv = fx.invite(admin, t, email, "EMPLOYEE");
        String token = inv.json("invitation", "token");
        ApiClient invitee = anonymous();
        invitee.csrf();
        assertThat(invitee.post("/api/v1/auth/invitations/redeem", Map.of("mode", "NEW_ACCOUNT", "token", token, "password", CANARY_PASSWORD,
                "displayName", "Canary Person")).status()).isEqualTo(200);
        // failed redemptions and failed logins (wrong password, unknown email) with canaries
        String badToken = "badtoken-" + TestFixtures.randomSuffix();
        invitee.post("/api/v1/auth/invitations/redeem", Map.of("mode", "NEW_ACCOUNT", "token", badToken, "password", CANARY_PASSWORD, "displayName", "X"));
        String ghost = "ghost-canary-" + TestFixtures.randomSuffix() + "@example.test";
        assertThat(anonymous().login(ghost, CANARY_PASSWORD).status()).isEqualTo(401);
        assertThat(anonymous().login(email, CANARY_PASSWORD + "-wrong").status()).isEqualTo(401);
        // password change and credential reset
        ApiClient session = anonymous();
        session.login(email, CANARY_PASSWORD);
        String newPassword = "CANARY-NEWSECRET-456-marimba-88";
        assertThat(session.post("/api/v1/me/password", Map.of("currentPassword", CANARY_PASSWORD, "newPassword", newPassword)).status()).isEqualTo(204);
        UserFx u = fx.member(t, AppRole.EMPLOYEE);
        ApiClient platform = fx.login(fx.platformAdmin());
        String resetToken = platform.post("/api/v1/platform/users/" + u.userId() + "/credential-reset", null).json("token");
        ApiClient redeemer = anonymous();
        redeemer.csrf();
        assertThat(redeemer.post("/api/v1/auth/credential-reset/redeem", Map.of("token", resetToken, "newPassword", "CANARY-RESET-789-bongo-99")).status()).isEqualTo(204);

        List<String> secrets = List.of(CANARY_PASSWORD, newPassword, "CANARY-RESET-789-bongo-99", token, badToken, resetToken,
                session.cookie(ApiClient.SESSION_COOKIE), session.cookie(ApiClient.CSRF_COOKIE), admin.cookie(ApiClient.SESSION_COOKIE),
                admin.cookie(ApiClient.CSRF_COOKIE), ghost, email);
        String logs = output.getAll();
        assertThat(logs).as("login failures are logged (the capture works) ...").contains("login failed emailHash=");
        for (String secret : secrets) {
            assertThat(logs).as("log must not contain a secret").doesNotContain(secret);
        }
        // ... and nothing sensitive was written to the audit table either
        for (String secret : secrets) {
            if (secret == null) {
                continue;
            }
            Integer hits = jdbc.sql("""
                    SELECT COUNT(*) FROM audit_event WHERE CHARINDEX(:s, ISNULL(details_json, '') + ISNULL(before_json, '') + ISNULL(after_json, '')
                        + ISNULL(correlation_id, '')) > 0""").param("s", secret).query(Integer.class).single();
            assertThat(hits).as("audit must not contain a secret").isZero();
        }
        // plain-text secrets are not stored anywhere in the identity tables either (only hashes)
        assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account WHERE password_hash LIKE '%CANARY%'").query(Integer.class).single()).isZero();
    }

    @Test
    void errorResponsesCarryNoStackTraceSqlOrClassNames_SEC_LOG_02() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        List<Response> errors = List.of(
                admin.get("/api/v1/tenants/" + t.id() + "/memberships/not-a-uuid"),
                admin.get("/api/v1/tenants/" + t.id() + "/memberships?sort=x;DROP"),
                admin.post("/api/v1/tenants/" + t.id() + "/invitations", "{not json"),
                admin.post("/api/v1/tenants/" + t.id() + "/invitations", Map.of("email", "x")),
                admin.get("/api/v1/no-such-endpoint"),
                anonymous().get("/api/v1/me"));
        for (Response r : errors) {
            assertThat(r.status()).isBetween(400, 499);
            assertThat(r.raw()).doesNotContain("at ai.spendguard").doesNotContain("java.").doesNotContain("Exception")
                    .doesNotContain("SELECT ").doesNotContain("com.microsoft").doesNotContain("org.springframework");
            assertThat(r.code()).isNotBlank();
            assertThat(r.json("correlationId")).isNotBlank();
        }
    }

    @Test
    void failedLoginLogsOnlyAnEmailHashPrefix_SEC_LOG_03(CapturedOutput output) {
        String email = "victim-" + TestFixtures.randomSuffix() + "@example.test";
        anonymous().login(email, "Some-Wrong-Password-5521");
        assertThat(output.getAll()).doesNotContain(email).doesNotContain("Some-Wrong-Password-5521").contains("login failed emailHash=");
    }
}
