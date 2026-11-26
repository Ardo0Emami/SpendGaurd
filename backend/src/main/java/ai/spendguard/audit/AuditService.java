package ai.spendguard.audit;

import ai.spendguard.audit.internal.Redactor;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.CorrelationIdFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only audit writer (07 section 9.3). {@link #record} joins the caller's transaction (the state change and its audit
 * event commit or roll back together, AC-11.3); {@link #recordIndependent} always commits on its own connection, for DENIED /
 * CONFLICT / FAILURE events that must survive the rollback of the failed operation (AC-11.4).
 */
@Service
public class AuditService {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Redactor redactor;
    private final IdGenerator ids;
    private final Clock clock;

    public AuditService(JdbcClient jdbc, ObjectMapper mapper, Redactor redactor, IdGenerator ids, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.redactor = redactor;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void record(AuditEntry e) {
        insert(e);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependent(AuditEntry e) {
        insert(e);
    }

    private void insert(AuditEntry e) {
        String corr = MDC.get(CorrelationIdFilter.MDC_KEY);
        jdbc.sql("""
                        INSERT INTO audit_event (id, tenant_id, actor_type, actor_id, resource_type, resource_id, expense_id, revision_no,
                                                 action, outcome, before_json, after_json, details_json, correlation_id, occurred_at)
                        VALUES (:id, :tenant, :actorType, :actor, :rtype, :rid, :expense, :rev, :action, :outcome, :before, :after,
                                :details, :corr, :at)
                        """)
                .param("id", ids.newId())
                .param("tenant", e.tenantId())
                .param("actorType", e.actorType().name())
                .param("actor", e.actorId())
                .param("rtype", e.resourceType())
                .param("rid", e.resourceId())
                .param("expense", e.expenseId())
                .param("rev", e.revisionNo())
                .param("action", e.action())
                .param("outcome", e.outcome().name())
                .param("before", json(e.resourceType(), e.before()))
                .param("after", json(e.resourceType(), e.after()))
                .param("details", json(e.resourceType(), e.details()))
                .param("corr", corr == null ? "no-correlation-id" : corr)
                .param("at", Wire.utc(clock))
                .update();
    }

    private String json(String resourceType, Map<String, Object> m) {
        Map<String, Object> safe = redactor.redact(resourceType, m);
        if (safe.isEmpty()) {
            return null;
        }
        try {
            return mapper.writeValueAsString(safe);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("audit payload is not serializable", ex);
        }
    }
}
