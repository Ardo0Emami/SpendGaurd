package ai.spendguard.shared.security;

import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Immutable per-request tenant context built by TenantAccessFilter from a fresh membership + tenant read (05 section 5).
 * The only legitimate source of tenant id, user id and roles for services and repositories.
 */
public record TenantContext(UUID tenantId, String slug, String displayName, ZoneId zone, String defaultCurrency,
                            UUID userId, UUID membershipId, Set<AppRole> roles, UUID orgUnitId, String employeeRole) {

    public static final String ATTRIBUTE = TenantContext.class.getName();

    public boolean has(Permission p) {
        return p.grantedTo(roles);
    }

    public boolean hasRole(AppRole r) {
        return roles.contains(r);
    }

    public boolean hasAny(AppRole... r) {
        return Arrays.stream(r).anyMatch(roles::contains);
    }

    /** The context of the current request; a tenant endpoint without one is answered as not found. */
    public static TenantContext current() {
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        Object ctx = ra == null ? null : ra.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        if (ctx instanceof TenantContext tc) {
            return tc;
        }
        throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }
}
