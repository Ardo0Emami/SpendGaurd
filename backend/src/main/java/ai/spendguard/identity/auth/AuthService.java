package ai.spendguard.identity.auth;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditEntry.Outcome;
import ai.spendguard.audit.AuditService;
import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.PlatformBootstrapRepository;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.identity.persistence.UserRepository.UserRow;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Login, password change, credential-setup redemption and first-admin bootstrap (05 sections 3.2-3.8). */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final MembershipRepository memberships;
    private final PlatformBootstrapRepository bootstrapRepo;
    private final PasswordHasher hasher;
    private final LoginThrottle throttle;
    private final SessionService sessions;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final JdbcClient jdbc;
    private final SpendGuardProperties props;

    public AuthService(UserRepository users, MembershipRepository memberships, PlatformBootstrapRepository bootstrapRepo,
                       PasswordHasher hasher, LoginThrottle throttle, SessionService sessions, AuditService audit, IdGenerator ids,
                       Clock clock, JdbcClient jdbc, SpendGuardProperties props) {
        this.users = users;
        this.memberships = memberships;
        this.bootstrapRepo = bootstrapRepo;
        this.hasher = hasher;
        this.throttle = throttle;
        this.sessions = sessions;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.jdbc = jdbc;
        this.props = props;
    }

    /** Verifies credentials; session handling is the caller's. Throws 401 INVALID_CREDENTIALS or 429 LOGIN_RATE_LIMITED. */
    public UserRow login(String email, String password, String ip) {
        String norm = Tokens.normalizeEmail(email);
        String emailHash = Tokens.sha256Hex(norm);
        Optional<LoginThrottle.Throttled> limited = throttle.check(emailHash, ip);
        if (limited.isPresent()) {
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, "Too many attempts; try again later.").retryAfter(limited.get().retryAfterSeconds());
        }
        Optional<UserRow> user = users.findByEmail(norm);
        boolean ok;
        if (password.length() > 1024) {
            ok = false; // never hash megabytes of attacker-chosen input
        } else if (user.isPresent()) {
            boolean matches = hasher.matches(password, user.get().passwordHash());
            ok = matches && user.get().enabled();
        } else {
            hasher.burn(password); // constant work for unknown accounts
            ok = false;
        }
        if (!ok) {
            throttle.recordFailure(emailHash, ip);
            UUID resource = user.map(UserRow::id).orElseGet(() -> UUID.nameUUIDFromBytes(emailHash.getBytes(StandardCharsets.UTF_8)));
            audit.record(AuditEntry.system(null, "USER_ACCOUNT", resource, "LOGIN_FAILED").outcome(Outcome.FAILURE)
                    .details(Map.of("emailHash", emailHash.substring(0, 16))));
            if (throttle.justLocked(emailHash)) {
                audit.record(AuditEntry.system(null, "USER_ACCOUNT", resource, "LOGIN_THROTTLED").outcome(Outcome.DENIED)
                        .details(Map.of("emailHash", emailHash.substring(0, 16))));
            }
            log.info("login failed emailHash={}", emailHash.substring(0, 16));
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS, "Invalid email or password.");
        }
        UserRow row = user.orElseThrow();
        throttle.recordSuccess(emailHash, ip);
        if (hasher.needsUpgrade(row.passwordHash())) {
            users.rehash(row.id(), hasher.encode(password));
        }
        audit.record(AuditEntry.user(null, row.id(), "USER_ACCOUNT", row.id(), "LOGIN_SUCCEEDED"));
        return row;
    }

    public void auditLogout(UUID userId) {
        audit.record(AuditEntry.user(null, userId, "USER_ACCOUNT", userId, "LOGOUT"));
    }

    /** Validates a new password for an existing account: policy, then reuse against the current and the last 4 hashes. */
    public List<FieldError> validateNewPassword(UserRow user, String field, String password) {
        List<FieldError> errors = new ArrayList<>(PasswordPolicy.check(password, field, context(user.email(), user.displayName(), user.id())));
        if (errors.isEmpty()) {
            boolean reused = hasher.matches(password, user.passwordHash());
            for (String old : users.historyHashes(user.id())) {
                reused |= hasher.matches(password, old);
            }
            if (reused) {
                errors.add(new FieldError(field, "PASSWORD_REUSED", "This password was used recently."));
            }
        }
        return errors;
    }

    /** POST /me/password: the controller rotates the current session id afterwards. */
    @Transactional
    public void changePassword(CurrentUser current, String currentPassword, String newPassword, String currentSessionId) {
        UserRow user = users.findById(current.id()).orElseThrow(() -> new ApiException(ErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required."));
        if (!hasher.matches(currentPassword, user.passwordHash())) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS, "The current password is incorrect.");
        }
        List<FieldError> errors = validateNewPassword(user, "newPassword", newPassword);
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        users.changePassword(user.id(), user.passwordHash(), hasher.encode(newPassword), Wire.utc(clock));
        sessions.deleteOthers(user.id(), currentSessionId);
        audit.record(AuditEntry.user(null, user.id(), "USER_ACCOUNT", user.id(), "PASSWORD_CHANGED"));
    }

    /** POST /auth/credential-reset/redeem: sets the password and invalidates every session of the user (05 section 3.7.5). */
    @Transactional
    public void redeemCredentialToken(String token, String newPassword) {
        LocalDateTime now = Wire.utc(clock);
        String tokenHash = Tokens.sha256Hex(token);
        Optional<UUID> userId = jdbc.sql("""
                        SELECT user_id FROM platform_reset_token WHERE token_hash = :h AND consumed_at IS NULL AND expires_at > :now""")
                .param("h", tokenHash).param("now", now).query((rs, i) -> UUID.fromString(rs.getString("user_id"))).optional();
        if (userId.isEmpty()) {
            hasher.burn(newPassword);
            throw new ApiException(ErrorCode.INVALID_TOKEN, "The token is invalid or has expired.");
        }
        UserRow user = users.findById(userId.get()).orElseThrow();
        List<FieldError> errors = validateNewPassword(user, "newPassword", newPassword);
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        int consumed = jdbc.sql("UPDATE platform_reset_token SET consumed_at = :now WHERE token_hash = :h AND consumed_at IS NULL AND expires_at > :now")
                .param("h", tokenHash).param("now", now).update();
        if (consumed != 1) {
            throw new ApiException(ErrorCode.INVALID_TOKEN, "The token is invalid or has expired.");
        }
        users.changePassword(user.id(), user.passwordHash(), hasher.encode(newPassword), now);
        sessions.deleteAll(user.id());
        audit.record(AuditEntry.user(null, user.id(), "USER_ACCOUNT", user.id(), "CREDENTIAL_RESET_REDEEMED"));
    }

    /** POST /auth/bootstrap (05 section 3.8). 404 once any platform admin exists or when no setup token is configured. */
    public UserRow bootstrap(String token, String displayName, String password) {
        String email = props.bootstrap().email();
        String expected = props.bootstrap().tokenSha256();
        if (email == null || email.isBlank() || expected == null || expected.isBlank() || users.anyPlatformAdmin()) {
            throw closed();
        }
        // token is verified BEFORE the transaction: a wrong token never takes the applock
        boolean tokenOk = MessageDigest.isEqual(Tokens.sha256Hex(token).getBytes(StandardCharsets.UTF_8),
                expected.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        if (!tokenOk) {
            throw new ApiException(ErrorCode.INVALID_TOKEN, "The setup token is invalid.");
        }
        String norm = Tokens.normalizeEmail(email);
        List<FieldError> errors = PasswordPolicy.check(password, "password", List.of(Tokens.localPart(norm), displayName));
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        UUID id = ids.newId();
        String hash = hasher.encode(password);
        PlatformBootstrapRepository.Result r = bootstrapRepo.bootstrap(id, email.trim(), norm, displayName, hash, ids.newId(),
                org.slf4j.MDC.get(ai.spendguard.shared.web.CorrelationIdFilter.MDC_KEY) == null ? "bootstrap"
                        : org.slf4j.MDC.get(ai.spendguard.shared.web.CorrelationIdFilter.MDC_KEY), Wire.utc(clock));
        return switch (r) {
            case CREATED -> users.findById(id).orElseThrow();
            case CLOSED -> throw closed();
            case BUSY -> throw new ApiException(ErrorCode.BOOTSTRAP_BUSY, "Bootstrap is busy; retry shortly.").retryAfter(1);
        };
    }

    private static ApiException closed() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }

    private List<String> context(String email, String displayName, UUID userId) {
        List<String> ctx = new ArrayList<>();
        ctx.add(Tokens.localPart(email));
        ctx.add(displayName);
        memberships.activeMembershipsOf(userId).forEach(m -> ctx.add(m.slug()));
        return ctx;
    }
}
