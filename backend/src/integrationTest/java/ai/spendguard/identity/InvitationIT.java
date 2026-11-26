package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.LoginThrottle;
import ai.spendguard.identity.auth.Tokens;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** Tenant-scoped invitations (05 section 3.7): SEC-INV-01..13, 18, SEC-ENUM-03. */
class InvitationIT extends ApiIntegrationTest {

    static final String NEW_PASSWORD = "Walnut-Harbor-Violin-5530";

    private static ObjectNode body(Response r) {
        ObjectNode n = ((ObjectNode) r.json()).deepCopy();
        n.remove(List.of("instance", "correlationId", "timestamp"));
        return n;
    }

    private Response redeem(ApiClient c, Map<String, Object> req) {
        if (c.cookie(ApiClient.CSRF_COOKIE) == null) {
            c.csrf();
        }
        return c.post("/api/v1/auth/invitations/redeem", req);
    }

    private Response redeemNew(ApiClient c, String token, String password) {
        return redeem(c, Map.of("mode", "NEW_ACCOUNT", "token", token, "password", password, "displayName", "Walt Newcomer"));
    }

    private Response redeemExisting(ApiClient c, String token, boolean consent) {
        return redeem(c, Map.of("mode", "EXISTING_ACCOUNT", "token", token, "consent", consent));
    }

    private ApiClient admin(TenantFx t) {
        return fx.login(fx.member(t, AppRole.TENANT_ADMIN));
    }

    private String hashOf(UUID userId) {
        return jdbc.sql("SELECT password_hash FROM user_account WHERE id = :id").param("id", userId).query(String.class).single();
    }

    private void assertInvalid(Response r) {
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("INVITATION_INVALID");
    }

    @Test
    void issueResponseIsIdenticalWhetherOrNotAnAccountExistsAndTouchesNoAccount_SEC_INV_01() {
        TenantFx t = fx.tenant();
        ApiClient admin = admin(t);
        UserFx existing = fx.user(); // account lives elsewhere (no membership here)
        String before = hashOf(existing.userId());
        int usersBefore = jdbc.sql("SELECT COUNT(*) FROM user_account").query(Integer.class).single();
        String fresh = TestFixtures.newEmail();

        Response a = fx.invite(admin, t, existing.email(), "EMPLOYEE");
        Response b = fx.invite(admin, t, fresh, "EMPLOYEE");
        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(a.node("invitation").fieldNames()).toIterable().containsExactlyInAnyOrder("token", "expiresAt");
        assertThat(a.json().fieldNames()).toIterable().containsExactlyElementsOf(() -> b.json().fieldNames());
        assertThat(a.json("status")).isEqualTo(b.json("status")).isEqualTo("INVITED");
        assertThat(a.json("invitation", "token")).hasSize(43).isNotEqualTo(b.json("invitation", "token"));
        assertThat(a.header("Location")).contains("/memberships/");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account").query(Integer.class).single()).isEqualTo(usersBefore);
        assertThat(hashOf(existing.userId())).isEqualTo(before);
        // the same tenant cannot invite the same email twice (reveals only the admin's own data)
        assertThat(fx.invite(admin, t, existing.email().toUpperCase(), "EMPLOYEE").status()).isEqualTo(409);
        // INVITED memberships carry no token and no account information
        Response list = admin.get(fx.path(t, "/memberships?status=INVITED"));
        assertThat(list.raw()).doesNotContain(a.json("invitation", "token")).doesNotContain("userId");
        assertThat(list.node("items")).hasSize(2).allSatisfy(i -> assertThat(i.get("invitationStatus").asText()).isEqualTo("VALID"));
    }

    @Test
    void newAccountRedemptionCreatesTheAccountActivatesTheMembershipAndStartsASession_SEC_INV_09_14() {
        TenantFx t = fx.tenant();
        ApiClient admin = admin(t);
        String email = TestFixtures.newEmail();
        String token = fx.invite(admin, t, email, "EMPLOYEE", "REVIEWER").json("invitation", "token");

        ApiClient invitee = anonymous();
        Response r = redeemNew(invitee, token, NEW_PASSWORD);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.header("Cache-Control")).contains("no-store");
        assertThat(r.header("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(r.json("user", "email")).isEqualTo(email);
        assertThat(r.node("memberships").get(0).get("roles")).extracting(n -> n.asText()).containsExactlyInAnyOrder("EMPLOYEE", "REVIEWER");
        assertThat(invitee.get("/api/v1/me").status()).isEqualTo(200);
        assertThat(anonymous().login(email, NEW_PASSWORD).status()).isEqualTo(200);

        // the token exists nowhere in plain: only its SHA-256, and no audit row mentions it
        assertThat(jdbc.sql("SELECT COUNT(*) FROM membership_invitation WHERE token_hash = :t").param("t", token).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM membership_invitation WHERE token_hash = :t").param("t", Tokens.sha256Hex(token)).query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE ISNULL(details_json, '') + ISNULL(after_json, '') + ISNULL(before_json, '') LIKE :p")
                .param("p", "%" + token + "%").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM audit_event WHERE tenant_id = :t AND action = 'INVITATION_REDEEMED' AND outcome = 'SUCCESS'
                AND details_json LIKE '%NEW_ACCOUNT%'""").param("t", t.id()).query(Integer.class).single()).isOne();
        // a used token is dead
        assertInvalid(redeemNew(anonymous(), token, NEW_PASSWORD));
    }

    @Test
    void newAccountForAnEmailThatAlreadyHasAnAccountIsRefusedAndThePasswordIsUntouched_SEC_INV_03_05() {
        TenantFx t = fx.tenant();
        UserFx victim = fx.user();
        String hash = hashOf(victim.userId());
        String token = fx.invite(admin(t), t, victim.email(), "EMPLOYEE").json("invitation", "token");
        Response viaAccountExists = redeemNew(anonymous(), token, NEW_PASSWORD);
        Response viaUnknownToken = redeemNew(anonymous(), Tokens.newToken(), NEW_PASSWORD);
        assertInvalid(viaAccountExists);
        assertThat(body(viaAccountExists)).isEqualTo(body(viaUnknownToken));
        assertThat(hashOf(victim.userId())).isEqualTo(hash);
        assertThat(anonymous().login(victim.email(), victim.password()).status()).isEqualTo(200);
    }

    @Test
    void everyFailureCauseGivesTheSameBody_SEC_INV_02() {
        TenantFx t = fx.tenant();
        ApiClient admin = admin(t);
        List<Response> failures = new ArrayList<>();

        failures.add(redeemNew(anonymous(), Tokens.newToken(), NEW_PASSWORD)); // unknown

        String used = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE").json("invitation", "token");
        assertThat(redeemNew(anonymous(), used, NEW_PASSWORD).status()).isEqualTo(200);
        failures.add(redeemNew(anonymous(), used, NEW_PASSWORD)); // used

        String expired = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE").json("invitation", "token");
        expire(expired);
        failures.add(redeemNew(anonymous(), expired, NEW_PASSWORD)); // expired

        Response toRevoke = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE");
        assertThat(admin.post(fx.path(t, "/invitations/") + toRevoke.json("membershipId") + "/revoke",
                Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(toRevoke.json("membershipId"))))).status()).isEqualTo(204);
        failures.add(redeemNew(anonymous(), toRevoke.json("invitation", "token"), NEW_PASSWORD)); // revoked

        Response toReissue = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE");
        String mid = toReissue.json("membershipId");
        Response re = admin.post(fx.path(t, "/invitations/") + mid + "/reissue", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid))));
        assertThat(re.status()).isEqualTo(201);
        failures.add(redeemNew(anonymous(), toReissue.json("invitation", "token"), NEW_PASSWORD)); // superseded by reissue

        UserFx other = fx.user();
        String accountExists = fx.invite(admin, t, other.email(), "EMPLOYEE").json("invitation", "token");
        failures.add(redeemNew(anonymous(), accountExists, NEW_PASSWORD)); // account exists
        String wrongMode = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE").json("invitation", "token");
        ApiClient bystander = fx.login(fx.user());
        failures.add(redeemExisting(bystander, wrongMode, true)); // EXISTING for an email without account / wrong session

        failures.forEach(this::assertInvalid);
        ObjectNode first = body(failures.get(0));
        failures.forEach(f -> assertThat(body(f)).isEqualTo(first));
    }

    @Test
    void existingAccountRedemptionNeedsTheSessionOfThatAccountAndConsent_SEC_INV_06_07_08() {
        TenantFx t = fx.tenant();
        UserFx me = fx.user();
        String hash = hashOf(me.userId());
        String token = fx.invite(admin(t), t, me.email(), "EMPLOYEE", "AUDITOR").json("invitation", "token");

        Response noSession = redeemExisting(anonymous(), token, true);
        assertThat(noSession.status()).isEqualTo(401);
        assertThat(noSession.code()).isEqualTo("AUTHENTICATION_REQUIRED");

        ApiClient someoneElse = fx.login(fx.user());
        assertInvalid(redeemExisting(someoneElse, token, true));

        ApiClient mine = fx.login(me);
        assertInvalid(redeemExisting(mine, token, false)); // no consent
        assertThat(jdbc.sql("SELECT COUNT(*) FROM membership WHERE tenant_id = :t AND status = 'INVITED'").param("t", t.id()).query(Integer.class).single())
                .as("membership stays INVITED").isOne();

        String before = mine.cookie(ApiClient.SESSION_COOKIE);
        Response ok = redeemExisting(mine, token, true);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(mine.cookie(ApiClient.SESSION_COOKIE)).as("session id rotated").isNotEqualTo(before);
        assertThat(ok.node("memberships")).hasSize(1);
        assertThat(hashOf(me.userId())).as("password never touched").isEqualTo(hash);
        assertThat(mine.get(fx.path(t, "/audit-events")).status()).isEqualTo(200); // AUDITOR role from the invitation
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :t AND action = 'INVITATION_REDEEMED' AND details_json LIKE '%EXISTING_ACCOUNT%'")
                .param("t", t.id()).query(Integer.class).single()).isOne();
    }

    @Test
    void expiredInvitationIsRejected_SEC_INV_11() {
        TenantFx t = fx.tenant();
        String token = fx.invite(admin(t), t, TestFixtures.newEmail(), "EMPLOYEE").json("invitation", "token");
        expire(token);
        assertInvalid(redeemNew(anonymous(), token, NEW_PASSWORD));
        Response list = fx.login(fx.member(t, AppRole.TENANT_ADMIN)).get(fx.path(t, "/memberships?status=INVITED"));
        assertThat(list.node("items").get(0).get("invitationStatus").asText()).isEqualTo("EXPIRED");
    }

    @Test
    void reissueInvalidatesTheOldTokenAndRevokeAndDeactivationKillTheCurrentOne_SEC_INV_12_13() {
        TenantFx t = fx.tenant();
        ApiClient admin = admin(t);
        Response first = fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE");
        String mid = first.json("membershipId");
        Response second = admin.post(fx.path(t, "/invitations/") + mid + "/reissue", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid))));
        assertThat(second.status()).isEqualTo(201);
        assertThat(second.json("invitation", "token")).isNotEqualTo(first.json("invitation", "token"));
        assertInvalid(redeemNew(anonymous(), first.json("invitation", "token"), NEW_PASSWORD));
        // stale version on reissue
        assertThat(admin.post(fx.path(t, "/invitations/") + mid + "/reissue", Map.of("expectedVersion", "0")).code()).isEqualTo("STALE_VERSION");
        // revoke: token dead, membership stays INVITED with REVOKED status; a second revoke has nothing to revoke
        String v = fx.membershipVersion(t.id(), UUID.fromString(mid));
        assertThat(admin.post(fx.path(t, "/invitations/") + mid + "/revoke", Map.of("expectedVersion", v)).status()).isEqualTo(204);
        assertInvalid(redeemNew(anonymous(), second.json("invitation", "token"), NEW_PASSWORD));
        assertThat(admin.post(fx.path(t, "/invitations/") + mid + "/revoke", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid)))).code())
                .isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(admin.get(fx.path(t, "/memberships/") + mid).json("invitationStatus")).isEqualTo("REVOKED");
        // reissue after revoke works; deactivating the INVITED membership revokes that token too
        Response third = admin.post(fx.path(t, "/invitations/") + mid + "/reissue", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid))));
        assertThat(third.status()).isEqualTo(201);
        Response off = admin.post(fx.path(t, "/memberships/") + mid + "/deactivate", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid))));
        assertThat(off.status()).as(off.raw()).isEqualTo(200);
        assertInvalid(redeemNew(anonymous(), third.json("invitation", "token"), NEW_PASSWORD));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :t AND action = 'INVITATION_REVOKED' AND details_json LIKE '%MEMBERSHIP_DEACTIVATED%'")
                .param("t", t.id()).query(Integer.class).single()).isOne();
    }

    @Test
    void fiveFailedRedemptionsLockTheInvitationAndReissueUnlocksIt_SEC_INV_04() {
        TenantFx t = fx.tenant();
        ApiClient admin = admin(t);
        UserFx owner = fx.user();
        Response inv = fx.invite(admin, t, owner.email(), "EMPLOYEE");
        String token = inv.json("invitation", "token");
        for (int i = 0; i < 5; i++) {
            assertInvalid(redeemNew(anonymous(), token, NEW_PASSWORD)); // token matches, but the account exists: counted per invitation
        }
        ApiClient mine = fx.login(owner);
        assertInvalid(redeemExisting(mine, token, true)); // would succeed, but the invitation is locked
        assertThat(admin.get(fx.path(t, "/memberships/") + inv.json("membershipId")).json("invitationStatus")).isEqualTo("LOCKED");
        // every attempt is audited as FAILURE, with a count and without the token
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :t AND action = 'INVITATION_REDEMPTION_FAILED' AND outcome = 'FAILURE'")
                .param("t", t.id()).query(Integer.class).single()).isEqualTo(6);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :t AND details_json LIKE '%\"locked\":true%'")
                .param("t", t.id()).query(Integer.class).single()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE details_json LIKE :p").param("p", "%" + token + "%").query(Integer.class).single()).isZero();
        // reissue creates a new, unlocked invitation
        String mid = inv.json("membershipId");
        Response re = admin.post(fx.path(t, "/invitations/") + mid + "/reissue", Map.of("expectedVersion", fx.membershipVersion(t.id(), UUID.fromString(mid))));
        assertThat(redeemExisting(mine, re.json("invitation", "token"), true).status()).isEqualTo(200);
    }

    @Test
    void concurrentDoubleRedemptionOfOneTokenSucceedsExactlyOnce_SEC_INV_10() throws Exception {
        TenantFx t = fx.tenant();
        String token = fx.invite(admin(t), t, TestFixtures.newEmail(), "EMPLOYEE").json("invitation", "token");
        List<Response> results = raceRedeem(List.of(token, token, token, token, token, token));
        assertThat(results.stream().filter(r -> r.status() == 200)).hasSize(1);
        results.stream().filter(r -> r.status() != 200).forEach(this::assertInvalid);
    }

    @Test
    void twoTenantsInvitingTheSameNewEmailConcurrentlyYieldExactlyOneNewAccount_SEC_INV_18() throws Exception {
        String email = TestFixtures.newEmail();
        TenantFx t1 = fx.tenant();
        TenantFx t2 = fx.tenant();
        String tok1 = fx.invite(admin(t1), t1, email, "EMPLOYEE").json("invitation", "token");
        String tok2 = fx.invite(admin(t2), t2, email, "EMPLOYEE").json("invitation", "token");
        List<Response> results = raceRedeem(List.of(tok1, tok2));
        assertThat(results.stream().filter(r -> r.status() == 200)).hasSize(1);
        assertThat(results.stream().filter(r -> r.status() == 422)).hasSize(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM user_account WHERE email_normalized = :e").param("e", email).query(Integer.class).single()).isOne();
        // the loser may use EXISTING_ACCOUNT after logging in
        ApiClient session = anonymous();
        assertThat(session.login(email, NEW_PASSWORD).status()).isEqualTo(200);
        String loserToken = results.get(0).status() == 200 ? tok2 : tok1;
        assertThat(redeemExisting(session, loserToken, true).status()).isEqualTo(200);
        assertThat(session.get("/api/v1/me").node("memberships")).hasSize(2);
    }

    @Test
    void twentyFailuresFromOneIpBlockThatIpForTheWindow_SEC_DOS_02() {
        // the test profile raises the limit (all tests share 127.0.0.1), so the production default of 20 is exercised on its own instance
        var props = new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("spendguard", ai.spendguard.shared.config.SpendGuardProperties.class);
        LoginThrottle strict = new LoginThrottle(jdbc, java.time.Clock.systemUTC(), props);
        String ip = "203.0.113." + (int) (Math.random() * 200);
        for (int i = 0; i < 19; i++) {
            strict.recordFailure(Tokens.sha256Hex("someone" + i), ip);
        }
        assertThat(strict.checkIp(ip)).isNotPresent();
        strict.recordFailure(Tokens.sha256Hex("someone-else"), ip);
        assertThat(strict.checkIp(ip)).hasValueSatisfying(t -> assertThat(t.retryAfterSeconds()).isBetween(800, 901));
        assertThat(strict.check(Tokens.sha256Hex("an-innocent-email"), ip)).as("whole IP is blocked").isPresent();
        assertThat(strict.check(Tokens.sha256Hex("an-innocent-email"), "198.51.100.7")).as("other IPs unaffected").isNotPresent();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private List<Response> raceRedeem(List<String> tokens) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tokens.size());
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Response>> fs = new ArrayList<>();
        try {
            List<ApiClient> clients = new ArrayList<>();
            for (int i = 0; i < tokens.size(); i++) {
                ApiClient c = anonymous();
                c.csrf();
                clients.add(c);
            }
            for (int i = 0; i < tokens.size(); i++) {
                ApiClient c = clients.get(i);
                String tok = tokens.get(i);
                fs.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return redeemNew(c, tok, NEW_PASSWORD);
                }, pool));
            }
            go.countDown();
            List<Response> out = new ArrayList<>();
            for (CompletableFuture<Response> f : fs) {
                out.add(f.get());
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private void expire(String token) {
        jdbc.sql("""
                UPDATE membership_invitation SET created_at = DATEADD(HOUR, -100, created_at), expires_at = DATEADD(HOUR, -1, SYSUTCDATETIME())
                WHERE token_hash = :h""").param("h", Tokens.sha256Hex(token)).update();
    }
}
