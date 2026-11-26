package ai.spendguard.platform;

import java.util.UUID;

/** Tenant metadata (10 section 3.2 {@code TenantDetail}); never financial data. */
public record TenantView(UUID id, String slug, String displayName, String status, String defaultCurrency, String timeZone,
                         String version, String createdAt, String suspendedAt) {}
