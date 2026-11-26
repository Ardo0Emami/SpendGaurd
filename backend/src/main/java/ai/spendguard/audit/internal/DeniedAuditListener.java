package ai.spendguard.audit.internal;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditEntry.Outcome;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.security.PermissionDenied;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Records every permission refusal as an independent DENIED event (07 section 9.2, AC-11.4); never breaks the 403 itself. */
@Component
class DeniedAuditListener {

    private static final Logger log = LoggerFactory.getLogger(DeniedAuditListener.class);

    private final AuditService audit;

    DeniedAuditListener(AuditService audit) {
        this.audit = audit;
    }

    @EventListener
    void on(PermissionDenied e) {
        try {
            // resource: the tenant for tenant paths, the acting user for platform paths
            boolean tenantScoped = e.tenantId() != null;
            AuditEntry entry = AuditEntry.user(e.tenantId(), e.userId(), tenantScoped ? "TENANT" : "USER_ACCOUNT",
                            tenantScoped ? e.tenantId() : e.userId(), "ACCESS_DENIED")
                    .outcome(Outcome.DENIED)
                    .details(Map.of("permission", e.permission(), "reason", e.reason()));
            audit.recordIndependent(entry);
        } catch (RuntimeException ex) {
            log.warn("could not record denied-access audit event", ex);
        }
    }
}
