package ai.spendguard.shared.security;

import static ai.spendguard.shared.security.AppRole.AUDITOR;
import static ai.spendguard.shared.security.AppRole.EMPLOYEE;
import static ai.spendguard.shared.security.AppRole.REVIEWER;
import static ai.spendguard.shared.security.AppRole.TENANT_ADMIN;

import java.util.EnumSet;
import java.util.Set;

/**
 * The permission matrix of 05 section 6.3, the single source of truth in code (unit-tested against the document table).
 * Resource-bound refinements (Y(own), Y(not own), drafts, directory projection) are applied by the owning service; the
 * hard constraints HC1-HC7 are never expressed here because they override any role union.
 */
public enum Permission {
    // Platform
    TENANT_LIFECYCLE_MANAGE(true),
    PLATFORM_ADMIN_MANAGE(true),
    MODEL_REGISTRY_MANAGE(true),
    PLATFORM_OPS_VIEW(true),
    // Tenant administration
    TENANT_VIEW(false, TENANT_ADMIN, EMPLOYEE, REVIEWER, AUDITOR),
    ORGUNIT_VIEW(false, TENANT_ADMIN, EMPLOYEE, REVIEWER, AUDITOR),
    ORGUNIT_MANAGE(false, TENANT_ADMIN),
    MEMBERSHIP_VIEW(false, TENANT_ADMIN, REVIEWER, AUDITOR),
    MEMBERSHIP_MANAGE(false, TENANT_ADMIN),
    ROLE_ASSIGN(false, TENANT_ADMIN),
    CATEGORY_VIEW(false, TENANT_ADMIN, EMPLOYEE, REVIEWER, AUDITOR),
    CATEGORY_MANAGE(false, TENANT_ADMIN),
    // Policies
    POLICY_VIEW(false, TENANT_ADMIN, EMPLOYEE, REVIEWER, AUDITOR),
    POLICY_MANAGE(false, TENANT_ADMIN),
    POLICY_PUBLISH(false, TENANT_ADMIN),
    // Expenses
    EXPENSE_CREATE(false, EMPLOYEE),
    EXPENSE_EDIT_OWN(false, EMPLOYEE),
    EXPENSE_SUBMIT_OWN(false, EMPLOYEE),
    EXPENSE_READ_OWN(false, EMPLOYEE, REVIEWER, AUDITOR),
    EXPENSE_READ_ANY(false, REVIEWER, AUDITOR),
    // Assessments and review
    ASSESSMENT_READ_OWN(false, EMPLOYEE),
    ASSESSMENT_READ(false, REVIEWER, AUDITOR),
    ASSESSMENT_RETRY(false, REVIEWER),
    REVIEW_QUEUE_VIEW(false, REVIEWER),
    REVIEW_DECIDE(false, REVIEWER),
    FEEDBACK_WRITE(false, REVIEWER),
    FEEDBACK_READ(false, REVIEWER, AUDITOR),
    DECISION_READ(false, EMPLOYEE, REVIEWER, AUDITOR),
    HISTORY_READ_OWN(false, EMPLOYEE, REVIEWER),
    HISTORY_READ(false, REVIEWER),
    // AI explanation
    EXPLANATION_GENERATE(false, REVIEWER),
    EXPLANATION_READ(false, REVIEWER, AUDITOR),
    EXPLANATION_RAW_READ(false, AUDITOR),
    EVIDENCE_READ(false, REVIEWER, AUDITOR),
    // Audit and monitoring
    AUDIT_READ_ALL(false, AUDITOR),
    AUDIT_READ_ADMIN(false, TENANT_ADMIN, AUDITOR),
    MONITORING_VIEW(false, TENANT_ADMIN, REVIEWER, AUDITOR),
    MODEL_VIEW(true, TENANT_ADMIN, REVIEWER, AUDITOR);

    private final boolean platformAdmin;
    private final Set<AppRole> roles;

    Permission(boolean platformAdmin, AppRole... roles) {
        this.platformAdmin = platformAdmin;
        this.roles = EnumSet.noneOf(AppRole.class);
        this.roles.addAll(java.util.Arrays.asList(roles));
    }

    /** Granted to the PLATFORM_ADMIN user flag (platform paths only; never to tenant data, HC3). */
    public boolean grantedToPlatformAdmin() {
        return platformAdmin;
    }

    public Set<AppRole> roles() {
        return Set.copyOf(roles);
    }

    public boolean grantedTo(Set<AppRole> held) {
        for (AppRole r : held) {
            if (roles.contains(r)) {
                return true;
            }
        }
        return false;
    }
}
