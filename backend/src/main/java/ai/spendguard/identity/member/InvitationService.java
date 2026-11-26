package ai.spendguard.identity.member;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditEntry.Outcome;
import ai.spendguard.audit.AuditService;
import ai.spendguard.identity.auth.LoginThrottle;
import ai.spendguard.identity.auth.PasswordHasher;
import ai.spendguard.identity.auth.PasswordPolicy;
import ai.spendguard.identity.auth.Tokens;
import ai.spendguard.identity.persistence.InvitationRepository;
import ai.spendguard.identity.persistence.InvitationRepository.Invitation;
import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.MembershipRepository.MembershipRow;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.identity.persistence.UserRepository.UserRow;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Tenant-scoped invitations (05 section 3.7, D5). Issuing creates an INVITED membership and a one-time token and never reads,
 * creates or links a user account; redemption is single-use, conditional, uniform in its failure (INVITATION_INVALID) and audited
 * on every attempt. The token is only ever hashed (SHA-256) and is never logged, audited or returned again.
 */
@Service
public class InvitationService {

    public static final Duration VALIDITY = Duration.ofHours(72);
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]+$");

    /** Identical shape for every issue/reissue, whether or not an account with the email exists. */
    public record Issued(UUID membershipId, String email, LocalDateTime expiresAt, String token) {}

    public record Redeemed(UUID userId, UUID tenantId, UUID membershipId) {}

    private sealed interface Attempt permits Success, Failure, Weak {}

    private record Success(Redeemed redeemed) implements Attempt {}

    private record Failure(Invitation invitation) implements Attempt {}

    private record Weak(Invitation invitation, List<FieldError> errors) implements Attempt {}

    private final InvitationRepository invitations;
    private final MembershipRepository memberships;
    private final UserRepository users;
    private final PasswordHasher hasher;
    private final LoginThrottle throttle;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final JdbcClient jdbc;
    private final TransactionOperations tx;

    public InvitationService(InvitationRepository invitations, MembershipRepository memberships, UserRepository users,
                             PasswordHasher hasher, LoginThrottle throttle, AuditService audit, IdGenerator ids, Clock clock,
                             JdbcClient jdbc, TransactionOperations tx) {
        this.invitations = invitations;
        this.memberships = memberships;
        this.users = users;
        this.hasher = hasher;
        this.throttle = throttle;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Transactional
    public Issued issue(UUID tenantId, UUID actor, String email, String displayName, UUID orgUnitId, String employeeRole,
                        List<AppRole> roles) {
        List<FieldError> errors = new ArrayList<>();
        if (email == null || email.length() > 320 || !EMAIL.matcher(email.trim()).matches()) {
            errors.add(new FieldError("email", "INVALID_FORMAT", "A valid email address is required."));
        }
        if (displayName == null || displayName.isBlank() || displayName.length() > 200) {
            errors.add(new FieldError("displayName", "INVALID_FORMAT", "Display name is required (max 200 characters)."));
        }
        if (roles == null || roles.isEmpty()) {
            errors.add(new FieldError("roles", "REQUIRED", "At least one role is required."));
        }
        String grade = employeeRole == null ? "STAFF" : employeeRole;
        if (!memberships.employeeRoleActive(tenantId, grade)) {
            errors.add(new FieldError("employeeRole", "UNKNOWN_REFERENCE", "Unknown employee role."));
        }
        if (orgUnitId != null && !memberships.orgUnitActive(tenantId, orgUnitId)) {
            errors.add(new FieldError("orgUnitId", "UNKNOWN_REFERENCE", "Unknown organisation unit."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        String norm = Tokens.normalizeEmail(email);
        // serializes concurrent invitations of the same email into one tenant (a transaction alone cannot under RCSI)
        if (!Applock.tryExclusive(jdbc, "spendguard:invite:" + tenantId + ":" + Tokens.sha256Hex(norm), 5_000)) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.").retryAfter(1);
        }
        if (memberships.emailHasMembership(tenantId, norm)) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A membership for this email already exists in this tenant.");
        }
        LocalDateTime now = Wire.utc(clock);
        UUID membershipId = ids.newId();
        memberships.insertInvited(tenantId, membershipId, orgUnitId, grade, now);
        for (AppRole r : roles.stream().distinct().toList()) {
            memberships.addRole(tenantId, membershipId, r.name(), now, actor);
        }
        Issued issued = newInvitation(tenantId, actor, membershipId, norm, displayName.trim(), now);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("emailHash", Tokens.emailHashPrefix(norm));
        after.put("orgUnitId", orgUnitId == null ? null : orgUnitId.toString());
        after.put("employeeRole", grade);
        after.put("roles", roles.stream().map(Enum::name).distinct().sorted().toList());
        after.put("status", "INVITED");
        audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "MEMBERSHIP_CREATED").after(after));
        audit.record(AuditEntry.user(tenantId, actor, "INVITATION", membershipId, "INVITATION_ISSUED")
                .details(Map.of("membershipId", membershipId.toString(), "expiresAt", Wire.ts(issued.expiresAt()))));
        return issued;
    }

    @Transactional
    public Issued reissue(UUID tenantId, UUID actor, UUID membershipId, String expectedVersion) {
        LocalDateTime now = Wire.utc(clock);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        long version = MembershipAdminService.parseVersion(expectedVersion);
        if (!"INVITED".equals(m.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only an invited membership can be reissued.");
        }
        MembershipAdminService.checkVersion(m, version);
        String norm = Tokens.normalizeEmail(m.email());
        invitations.revokeOpen(tenantId, membershipId, now);
        Issued issued = newInvitation(tenantId, actor, membershipId, norm, m.displayName(), now);
        bump(tenantId, m, now);
        audit.record(AuditEntry.user(tenantId, actor, "INVITATION", membershipId, "INVITATION_REISSUED")
                .details(Map.of("membershipId", membershipId.toString(), "expiresAt", Wire.ts(issued.expiresAt()), "priorInvalidated", true)));
        return issued;
    }

    @Transactional
    public void revoke(UUID tenantId, UUID actor, UUID membershipId, String expectedVersion) {
        LocalDateTime now = Wire.utc(clock);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        long version = MembershipAdminService.parseVersion(expectedVersion);
        if (!"INVITED".equals(m.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only an invited membership has an invitation to revoke.");
        }
        MembershipAdminService.checkVersion(m, version);
        if (invitations.revokeOpen(tenantId, membershipId, now) == 0) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "There is no outstanding invitation to revoke.");
        }
        bump(tenantId, m, now);
        audit.record(AuditEntry.user(tenantId, actor, "INVITATION", membershipId, "INVITATION_REVOKED")
                .details(Map.of("membershipId", membershipId.toString(), "reason", "ADMIN_REVOKE")));
    }

    /** Revokes the outstanding invitation of a membership being deactivated (called inside the deactivation transaction). */
    public void revokeForDeactivation(UUID tenantId, UUID actor, UUID membershipId, LocalDateTime now) {
        if (invitations.revokeOpen(tenantId, membershipId, now) > 0) {
            audit.record(AuditEntry.user(tenantId, actor, "INVITATION", membershipId, "INVITATION_REVOKED")
                    .details(Map.of("membershipId", membershipId.toString(), "reason", "MEMBERSHIP_DEACTIVATED")));
        }
    }

    private Issued newInvitation(UUID tenantId, UUID actor, UUID membershipId, String norm, String displayName, LocalDateTime now) {
        String token = Tokens.newToken();
        LocalDateTime expires = now.plus(VALIDITY);
        invitations.insert(ids.newId(), tenantId, membershipId, norm, displayName, Tokens.sha256Hex(token), expires, actor, now);
        return new Issued(membershipId, norm, expires, token);
    }

    private void bump(UUID tenantId, MembershipRow m, LocalDateTime now) {
        memberships.update(tenantId, m.id(), m.version(), "status = status", Map.of(), now);
    }

    // ------------------------------------------------------------------------------------------------ redemption

    /**
     * Redeems an invitation. {@code sessionUser} is the account of the caller's authenticated session (EXISTING_ACCOUNT) or null.
     * Every failure cause ends in the same 422 INVITATION_INVALID; only a weak password for an otherwise valid NEW_ACCOUNT token is
     * reported differently (after the token was validated, so it reveals nothing about invalid tokens).
     */
    public Redeemed redeem(boolean newAccount, String token, String password, String displayName, Boolean consent, UUID sessionUser, String ip) {
        Optional<LoginThrottle.Throttled> limited = throttle.checkIp(ip);
        if (limited.isPresent()) {
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, "Too many attempts; try again later.").retryAfter(limited.get().retryAfterSeconds());
        }
        String tokenHash = Tokens.sha256Hex(token);
        Attempt result = tx.execute(status -> attempt(status, newAccount, tokenHash, password, displayName, consent, sessionUser));
        if (result instanceof Success s) {
            return s.redeemed();
        }
        Invitation inv = result instanceof Failure f ? f.invitation() : ((Weak) result).invitation();
        boolean weak = result instanceof Weak;
        recordFailure(inv, tokenHash, weak ? "WEAK_PASSWORD" : "INVALID", !weak, ip);
        if (weak) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", ((Weak) result).errors(), Map.of());
        }
        throw new ApiException(ErrorCode.INVITATION_INVALID, "The invitation is invalid, expired or already used.");
    }

    private Attempt attempt(org.springframework.transaction.TransactionStatus status, boolean newAccount, String tokenHash,
                            String password, String displayName, Boolean consent, UUID sessionUser) {
        LocalDateTime now = Wire.utc(clock);
        Optional<Invitation> found = invitations.findByTokenHash(tokenHash);
        Invitation inv = found.orElse(null);
        boolean valid = inv != null && inv.consumedAt() == null && inv.revokedAt() == null && inv.expiresAt().isAfter(now)
                && inv.failedAttempts() < 5 && "INVITED".equals(inv.membershipStatus());
        // constant work: the account lookup and a dummy hash run on every attempt (05 section 3.7.2)
        Optional<UserRow> account = users.findByEmail(inv == null ? "" : inv.emailNormalized());
        if (newAccount) {
            if (!valid || account.isPresent()) {
                hasher.burn(password == null ? "" : password);
                return new Failure(inv);
            }
            List<FieldError> errors = new ArrayList<>(PasswordPolicy.check(password, "password",
                    List.of(Tokens.localPart(inv.emailNormalized()), displayName == null ? "" : displayName)));
            if (displayName == null || displayName.isBlank() || displayName.length() > 200) {
                errors.add(new FieldError("displayName", "INVALID_FORMAT", "Display name is required (max 200 characters)."));
            }
            if (!errors.isEmpty()) {
                return new Weak(inv, errors);
            }
            UUID userId = ids.newId();
            try {
                users.insert(userId, inv.emailNormalized(), inv.emailNormalized(), displayName.trim(), hasher.encode(password), false, now);
            } catch (DuplicateKeyException e) {
                status.setRollbackOnly(); // another tenant's NEW_ACCOUNT redemption won the email (05 section 3.7.3)
                return new Failure(inv);
            }
            return finish(status, inv, userId, "NEW_ACCOUNT", now);
        }
        // EXISTING_ACCOUNT: the session account must own the invited email and consent explicitly; its password is never read
        Optional<UserRow> me = sessionUser == null ? Optional.empty() : users.findById(sessionUser).filter(UserRow::enabled);
        hasher.burn("x");
        if (!valid || account.isEmpty() || me.isEmpty() || !Boolean.TRUE.equals(consent)
                || !me.get().id().equals(account.get().id())) {
            return new Failure(inv);
        }
        try {
            return finish(status, inv, me.get().id(), "EXISTING_ACCOUNT", now);
        } catch (DuplicateKeyException e) {
            status.setRollbackOnly(); // the account already has a membership in this tenant
            return new Failure(inv);
        }
    }

    private Attempt finish(org.springframework.transaction.TransactionStatus status, Invitation inv, UUID userId, String mode, LocalDateTime now) {
        if (!invitations.consume(inv.id(), now)) { // single use: a concurrent second redemption changes zero rows
            status.setRollbackOnly();
            return new Failure(inv);
        }
        if (!memberships.activate(inv.tenantId(), inv.membershipId(), userId, now)) {
            status.setRollbackOnly();
            return new Failure(inv);
        }
        audit.record(AuditEntry.user(inv.tenantId(), userId, "INVITATION", inv.membershipId(), "INVITATION_REDEEMED")
                .details(Map.of("mode", mode, "membershipId", inv.membershipId().toString())));
        return new Success(new Redeemed(userId, inv.tenantId(), inv.membershipId()));
    }

    /** Own transaction after the redemption rolled back: counter, audit event (no token) and IP failure. */
    private void recordFailure(Invitation inv, String tokenHash, String reason, boolean count, String ip) {
        UUID resource = inv != null ? inv.membershipId() : UUID.nameUUIDFromBytes(tokenHash.getBytes(StandardCharsets.UTF_8));
        tx.executeWithoutResult(s -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reason", reason);
            if (inv != null && count) {
                int n = invitations.incrementFailed(inv.id());
                details.put("failureCount", n);
                details.put("locked", n >= 5);
            }
            audit.record(AuditEntry.system(inv == null ? null : inv.tenantId(), "INVITATION", resource, "INVITATION_REDEMPTION_FAILED")
                    .outcome(Outcome.FAILURE).details(details));
        });
        throttle.recordFailure(LoginThrottle.ANONYMOUS, ip);
    }
}
