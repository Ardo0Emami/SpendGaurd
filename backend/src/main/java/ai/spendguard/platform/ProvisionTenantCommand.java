package ai.spendguard.platform;

public record ProvisionTenantCommand(String slug, String displayName, String defaultCurrency, String timeZone) {}
