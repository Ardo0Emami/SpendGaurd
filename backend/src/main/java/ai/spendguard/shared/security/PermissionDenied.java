package ai.spendguard.shared.security;

import java.util.UUID;

/** Published when an authenticated caller is refused for a missing permission; the audit module records it independently (DENIED). */
public record PermissionDenied(UUID tenantId, UUID userId, String permission, String reason) {}
