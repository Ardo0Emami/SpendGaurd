package ai.spendguard.identity.platform;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.identity.auth.PasswordHasher;
import ai.spendguard.identity.auth.SessionService;
import ai.spendguard.identity.auth.Tokens;
import ai.spendguard.identity.member.InvitationService;
import ai.spendguard.identity.persistence.InvitationRepository;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.identity.persistence.UserRepository.UserRow;
import ai.spendguard.platform.ProvisionTenantCommand;
import ai.spendguard.platform.TenantLifecycleService;
import ai.spendguard.platform.TenantView;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Platform-admin operations that touch accounts (05 sections 3.7.5, 3.8): tenant provisioning with its initial admin invitation,
 * platform admins (credential-setup token), the last-admin rule, and the credential reset that invalidates every session and
 * outstanding token of a user.
 */
@Service
public class PlatformAdminService {

    public static final Duration TOKEN_VALIDITY = Duration.ofHours(72);

    public record Provisioned(TenantView tenant, InvitationService.Issued initialAdmin) {}

    public record CredentialToken(String token, LocalDateTime expiresAt) {}

    private final UserRepository users;
    private final InvitationRepository invitations;
    private final TenantLifecycleService tenants;
    private final InvitationService invitationService;
    private final SessionService sessions;
    private final PasswordHasher hasher;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final JdbcClient jdbc;

    public PlatformAdminService(UserRepository users, InvitationRepository invitations, TenantLifecycleService tenants,
                                InvitationService invitationService, SessionService sessions, PasswordHasher hasher, AuditService audit,
                                IdGenerator ids, Clock clock, JdbcClient jdbc) {
        this.users = users;
        this.invitations = invitations;
        this.tenants = tenants;
        this.invitationService = invitationService;
        this.sessions = sessions;
        this.hasher = hasher;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    /** Tenant + seeded reference lists + INVITED TENANT_ADMIN membership and its one-time token, in one transaction. */
    @Transactional
    public Provisioned provisionTenant(UUID actor, ProvisionTenantCommand cmd, String adminEmail, String adminDisplayName) {
        TenantView tenant = tenants.provision(actor, cmd);
        InvitationService.Issued issued = invitationService.issue(tenant.id(), actor, adminEmail, adminDisplayName, null, "STAFF",
                List.of(AppRole.TENANT_ADMIN));
        return new Provisioned(tenant, issued);
    }

    public List<UserRow> admins() {
        return users.platformAdmins();
    }

    @Transactional
    public Map.Entry<UserRow, CredentialToken> createAdmin(UUID actor, String email, String displayName) {
        List<FieldError> errors = new java.util.ArrayList<>();
        if (email == null || !email.matches("^[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]+$") || email.length() > 320) {
            errors.add(new FieldError("email", "INVALID_FORMAT", "A valid email address is required."));
        }
        if (displayName == null || displayName.isBlank() || displayName.length() > 200) {
            errors.add(new FieldError("displayName", "INVALID_FORMAT", "Display name is required (max 200 characters)."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        String norm = Tokens.normalizeEmail(email);
        LocalDateTime now = Wire.utc(clock);
        UserRow user = users.findByEmail(norm).orElse(null);
        if (user != null && user.platformAdmin()) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "This account is already a platform administrator.");
        }
        UUID id;
        if (user == null) {
            id = ids.newId();
            // nobody knows the password: the account becomes usable only through the credential-setup token
            users.insert(id, email.trim(), norm, displayName.trim(), hasher.unusableHash(), true, now);
        } else {
            id = user.id();
            users.setPlatformAdmin(id, true, now);
        }
        CredentialToken token = newCredentialToken(id, actor, now);
        audit.record(AuditEntry.user(null, actor, "USER_ACCOUNT", id, "PLATFORM_ADMIN_CREATED")
                .details(Map.of("maskedEmail", Tokens.maskEmail(norm), "isPlatformAdmin", true)));
        return Map.entry(users.findById(id).orElseThrow(), token);
    }

    @Transactional
    public void removeAdmin(UUID actor, UUID userId) {
        if (!Applock.tryExclusive(jdbc, "spendguard:platform-admins", 10_000)) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.").retryAfter(1);
        }
        UserRow user = users.findById(userId).filter(UserRow::platformAdmin)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
        if (users.countPlatformAdminsLocking() <= 1) {
            audit.recordIndependent(AuditEntry.user(null, actor, "USER_ACCOUNT", userId, "PLATFORM_ADMIN_REMOVED")
                    .outcome(AuditEntry.Outcome.CONFLICT).details(Map.of("reason", "LAST_PLATFORM_ADMIN")));
            throw new ApiException(ErrorCode.LAST_PLATFORM_ADMIN, "The last platform administrator cannot be removed.");
        }
        users.setPlatformAdmin(user.id(), false, Wire.utc(clock));
        audit.record(AuditEntry.user(null, actor, "USER_ACCOUNT", userId, "PLATFORM_ADMIN_REMOVED").details(Map.of("isPlatformAdmin", false)));
    }

    /** Invalidates all sessions and every outstanding invitation / reset token of the user, then issues one new token. */
    @Transactional
    public CredentialToken credentialReset(UUID actor, UUID userId) {
        UserRow user = users.findById(userId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
        LocalDateTime now = Wire.utc(clock);
        sessions.deleteAll(userId);
        invitations.revokeOpenForEmail(user.emailNormalized(), now);
        jdbc.sql("UPDATE platform_reset_token SET consumed_at = :now WHERE user_id = :u AND consumed_at IS NULL")
                .param("now", now).param("u", userId).update();
        CredentialToken token = newCredentialToken(userId, actor, now);
        audit.record(AuditEntry.user(null, actor, "USER_ACCOUNT", userId, "CREDENTIAL_RESET_ISSUED"));
        return token;
    }

    private CredentialToken newCredentialToken(UUID userId, UUID actor, LocalDateTime now) {
        String token = Tokens.newToken();
        LocalDateTime expires = now.plus(TOKEN_VALIDITY);
        jdbc.sql("""
                        INSERT INTO platform_reset_token (id, user_id, token_hash, expires_at, issued_by_user_id, created_at)
                        VALUES (:id, :u, :h, :exp, :by, :now)""")
                .param("id", ids.newId()).param("u", userId).param("h", Tokens.sha256Hex(token)).param("exp", expires)
                .param("by", actor).param("now", now).update();
        return new CredentialToken(token, expires);
    }
}
