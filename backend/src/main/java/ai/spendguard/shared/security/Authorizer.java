package ai.spendguard.shared.security;

import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.util.Collection;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The permission evaluator (05 sections 6, 8, 9): role union from {@link Permission}, then the hard constraints that cross
 * tables. Visibility is checked first by the caller (a not-visible resource is a 404 and never reaches here); a visible
 * resource with a missing permission is a 403, audited as an independent DENIED event.
 */
@Component
public class Authorizer {

    private final ApplicationEventPublisher events;

    public Authorizer(ApplicationEventPublisher events) {
        this.events = events;
    }

    public boolean has(Permission p) {
        return TenantContext.current().has(p);
    }

    /** 403 ACCESS_DENIED unless the current tenant membership grants the permission. */
    public TenantContext require(Permission p) {
        TenantContext ctx = TenantContext.current();
        if (!ctx.has(p)) {
            events.publishEvent(new PermissionDenied(ctx.tenantId(), ctx.userId(), p.name(), "MISSING_PERMISSION"));
            throw new ApiException(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.");
        }
        return ctx;
    }

    /** Platform paths: the PLATFORM_ADMIN flag only, loaded fresh per request (HC3). */
    public CurrentUser requirePlatform(Permission p) {
        CurrentUser u = CurrentUser.current();
        if (!u.platformAdmin() || !p.grantedToPlatformAdmin()) {
            events.publishEvent(new PermissionDenied(null, u.id(), p.name(), "MISSING_PERMISSION"));
            throw new ApiException(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.");
        }
        return u;
    }

    /** HC1: the actor can never act on their own expense, whatever roles they hold. Compared by user id. */
    public static void assertNotOwnExpense(UUID actorUserId, UUID expenseOwnerUserId) {
        if (actorUserId != null && actorUserId.equals(expenseOwnerUserId)) {
            throw new ApiException(ErrorCode.SELF_REVIEW_FORBIDDEN, "You cannot act on your own expense.");
        }
    }

    /** Anti-escalation (05 section 7): only a TENANT_ADMIN of the tenant may grant TENANT_ADMIN. */
    public void assertCanGrant(TenantContext ctx, Collection<AppRole> roles) {
        if (roles.contains(AppRole.TENANT_ADMIN) && !ctx.hasRole(AppRole.TENANT_ADMIN)) {
            events.publishEvent(new PermissionDenied(ctx.tenantId(), ctx.userId(), "SCOPE_EXCEEDED", "GRANT_BEYOND_SCOPE"));
            throw new ApiException(ErrorCode.SCOPE_EXCEEDED, "You cannot grant a role beyond your own scope.");
        }
    }
}
