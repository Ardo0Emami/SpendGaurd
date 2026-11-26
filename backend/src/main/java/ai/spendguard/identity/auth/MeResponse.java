package ai.spendguard.identity.auth;

import java.util.List;
import java.util.UUID;

/**
 * {@code MeResponse} of 10 section 4.6 plus the per-membership tenant time zone and default currency the SPA needs (frontend
 * WIRE-ASSUMPTIONS item 12): available both nested under {@code tenant} and flat on the membership.
 */
public record MeResponse(User user, List<Membership> memberships) {

    public record User(UUID id, String email, String displayName, boolean isPlatformAdmin) {}

    public record Tenant(UUID id, String slug, String displayName, String status, String timeZone, String defaultCurrency) {}

    public record Membership(UUID tenantId, String slug, String displayName, String tenantStatus, UUID membershipId, List<String> roles,
                             String timeZone, String defaultCurrency, Tenant tenant) {}
}
