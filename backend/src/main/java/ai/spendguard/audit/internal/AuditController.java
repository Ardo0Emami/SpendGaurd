package ai.spendguard.audit.internal;

import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.CursorCodec;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read models 2 and 3 of 07 section 10 (10 section 3.9). There is deliberately no write, update or delete route (AC-11.2).
 * TENANT_ADMIN sees the administrative resource types only; AUDITOR sees everything of the tenant; the expense journey is
 * AUDITOR only.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
class AuditController {

    /** 05 section 6.3 row 33. */
    static final Set<String> ADMIN_TYPES = Set.of("TENANT", "MEMBERSHIP", "INVITATION", "ROLE", "ORG_UNIT", "CATEGORY", "POLICY",
            "POLICY_VERSION", "AUTH");

    private static final String COLUMNS = """
            seq, id, tenant_id, actor_type, actor_id, resource_type, resource_id, expense_id, revision_no, action, outcome,
            before_json, after_json, correlation_id, occurred_at""";

    private final JdbcClient jdbc;
    private final Authorizer authz;
    private final CursorCodec cursors;
    private final ObjectMapper mapper;

    AuditController(JdbcClient jdbc, Authorizer authz, CursorCodec cursors, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.authz = authz;
        this.cursors = cursors;
        this.mapper = mapper;
    }

    @GetMapping("/audit-events")
    Map<String, Object> list(HttpServletRequest req, @PathVariable String tenantId,
                             @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor,
                             @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                             @RequestParam(required = false) String resourceType, @RequestParam(required = false) String resourceId,
                             @RequestParam(required = false) String action, @RequestParam(required = false) String actorId,
                             @RequestParam(required = false) String outcome, @RequestParam(required = false) String correlationId) {
        Params.allowOnly(req, "limit", "cursor", "from", "to", "resourceType", "resourceId", "action", "actorId", "outcome",
                "correlationId");
        TenantContext ctx = authz.require(Permission.AUDIT_READ_ADMIN);
        boolean all = ctx.has(Permission.AUDIT_READ_ALL);
        Long after = cursors.decode(cursor);
        int max = Params.limit(limit, 50);

        List<String> where = new ArrayList<>(List.of("tenant_id = :tenant"));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenant", ctx.tenantId());
        if (after != null) {
            where.add("seq < :after");
            p.put("after", after);
        }
        addCommonFilters(where, p, from, to, resourceId, action, actorId, outcome, correlationId);
        List<String> requested = Params.csv(resourceType);
        if (!all) {
            // administrative set only; any other requested type simply yields nothing (10 section 3.9)
            List<String> types = requested.isEmpty() ? new ArrayList<>(ADMIN_TYPES) : requested.stream().filter(ADMIN_TYPES::contains).toList();
            if (types.isEmpty()) {
                return Map.of("items", List.of());
            }
            where.add("resource_type IN (:types)");
            p.put("types", types);
        } else if (!requested.isEmpty()) {
            where.add("resource_type IN (:types)");
            p.put("types", requested);
        }
        return page(where, p, "seq DESC", max);
    }

    @GetMapping("/expenses/{expenseId}/audit-events")
    Map<String, Object> journey(HttpServletRequest req, @PathVariable String tenantId, @PathVariable String expenseId,
                                @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor,
                                @RequestParam(required = false) Integer revisionNo) {
        Params.allowOnly(req, "limit", "cursor", "revisionNo");
        TenantContext ctx = authz.require(Permission.AUDIT_READ_ALL);
        UUID expense = Params.uuidOrNull(expenseId);
        // drafts are private (HC6): an expense that was never submitted is invisible even to the auditor
        Integer visible = expense == null ? 0 : jdbc.sql("SELECT COUNT(*) FROM expense WHERE tenant_id = :t AND id = :e AND status <> 'DRAFT'")
                .param("t", ctx.tenantId()).param("e", expense).query(Integer.class).single();
        if (visible == 0) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        Long after = cursors.decode(cursor);
        List<String> where = new ArrayList<>(List.of("tenant_id = :tenant", "expense_id = :expense"));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenant", ctx.tenantId());
        p.put("expense", expense);
        if (after != null) {
            where.add("seq > :after");
            p.put("after", after);
        }
        if (revisionNo != null) {
            where.add("revision_no = :rev");
            p.put("rev", revisionNo);
        }
        return page(where, p, "seq ASC", Params.limit(limit, 100));
    }

    private void addCommonFilters(List<String> where, Map<String, Object> p, String from, String to, String resourceId, String action,
                                  String actorId, String outcome, String correlationId) {
        if (from != null) {
            where.add("occurred_at >= :from");
            p.put("from", instant(from));
        }
        if (to != null) {
            where.add("occurred_at <= :to");
            p.put("to", instant(to));
        }
        if (resourceId != null) {
            where.add("resource_id = :rid");
            p.put("rid", Params.uuidOrNull(resourceId)); // malformed id matches nothing
        }
        if (actorId != null) {
            where.add("actor_id = :actor");
            p.put("actor", Params.uuidOrNull(actorId));
        }
        if (!Params.csv(action).isEmpty()) {
            where.add("action IN (:actions)");
            p.put("actions", Params.csv(action));
        }
        if (!Params.csv(outcome).isEmpty()) {
            where.add("outcome IN (:outcomes)");
            p.put("outcomes", Params.csv(outcome));
        }
        if (correlationId != null) {
            where.add("correlation_id = :corr");
            p.put("corr", correlationId);
        }
    }

    private static LocalDateTime instant(String s) {
        try {
            return LocalDateTime.ofInstant(Instant.parse(s), ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Invalid timestamp; use ISO-8601 UTC.");
        }
    }

    private Map<String, Object> page(List<String> where, Map<String, Object> params, String order, int max) {
        String sql = "SELECT TOP (:fetch) " + COLUMNS + " FROM audit_event WHERE " + String.join(" AND ", where) + " ORDER BY " + order;
        JdbcClient.StatementSpec spec = jdbc.sql(sql).param("fetch", max + 1);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        List<Object[]> rows = spec.query((rs, i) -> new Object[]{rs.getLong("seq"), event(rs)}).list();
        boolean more = rows.size() > max;
        List<Object> items = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), max); i++) {
            items.add(rows.get(i)[1]);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("nextCursor", more ? cursors.encode((Long) rows.get(max - 1)[0]) : null);
        return body;
    }

    private Map<String, Object> event(java.sql.ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Rows.uuid(rs, "id"));
        m.put("occurredAt", Wire.ts(Rows.ts(rs, "occurred_at")));
        m.put("actorType", rs.getString("actor_type"));
        m.put("actorId", Rows.uuid(rs, "actor_id"));
        m.put("tenantId", Rows.uuid(rs, "tenant_id"));
        m.put("resourceType", rs.getString("resource_type"));
        m.put("resourceId", Rows.uuid(rs, "resource_id"));
        m.put("action", rs.getString("action"));
        m.put("expenseId", Rows.uuid(rs, "expense_id"));
        int rev = rs.getInt("revision_no");
        m.put("revisionNo", rs.wasNull() ? null : rev);
        m.put("outcome", rs.getString("outcome"));
        m.put("before", json(rs.getString("before_json")));
        m.put("after", json(rs.getString("after_json")));
        m.put("correlationId", rs.getString("correlation_id"));
        return m;
    }

    private JsonNode json(String s) {
        try {
            return s == null ? null : mapper.readTree(s);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}
