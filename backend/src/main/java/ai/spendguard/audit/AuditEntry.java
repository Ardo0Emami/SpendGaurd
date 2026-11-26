package ai.spendguard.audit;

import java.util.Map;
import java.util.UUID;

/**
 * One audit event to write (07 section 9). {@code before}/{@code after}/{@code details} are passed through the Redactor
 * allow-list of the {@code resourceType}: anything not listed is dropped, so tokens and passwords cannot reach the table.
 */
public record AuditEntry(UUID tenantId, ActorType actorType, UUID actorId, String resourceType, UUID resourceId, UUID expenseId,
                         Integer revisionNo, String action, Outcome outcome, Map<String, Object> before,
                         Map<String, Object> after, Map<String, Object> details) {

    public enum ActorType { USER, SYSTEM }

    public enum Outcome { SUCCESS, DENIED, CONFLICT, FAILURE }

    public static AuditEntry user(UUID tenantId, UUID actorId, String resourceType, UUID resourceId, String action) {
        return new AuditEntry(tenantId, ActorType.USER, actorId, resourceType, resourceId, null, null, action, Outcome.SUCCESS, null, null, null);
    }

    public static AuditEntry system(UUID tenantId, String resourceType, UUID resourceId, String action) {
        return new AuditEntry(tenantId, ActorType.SYSTEM, null, resourceType, resourceId, null, null, action, Outcome.SUCCESS, null, null, null);
    }

    public AuditEntry outcome(Outcome o) {
        return new AuditEntry(tenantId, actorType, actorId, resourceType, resourceId, expenseId, revisionNo, action, o, before, after, details);
    }

    public AuditEntry before(Map<String, Object> b) {
        return new AuditEntry(tenantId, actorType, actorId, resourceType, resourceId, expenseId, revisionNo, action, outcome, b, after, details);
    }

    public AuditEntry after(Map<String, Object> a) {
        return new AuditEntry(tenantId, actorType, actorId, resourceType, resourceId, expenseId, revisionNo, action, outcome, before, a, details);
    }

    public AuditEntry details(Map<String, Object> d) {
        return new AuditEntry(tenantId, actorType, actorId, resourceType, resourceId, expenseId, revisionNo, action, outcome, before, after, d);
    }

    public AuditEntry expense(UUID expense, Integer revision) {
        return new AuditEntry(tenantId, actorType, actorId, resourceType, resourceId, expense, revision, action, outcome, before, after, details);
    }
}
