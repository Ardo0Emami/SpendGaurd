package ai.spendguard.shared.security;

/** Tenant roles (05 section 6.1). PLATFORM_ADMIN is a user flag, not a role; it can never be granted through the API. */
public enum AppRole { TENANT_ADMIN, EMPLOYEE, REVIEWER, AUDITOR }
