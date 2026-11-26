package ai.spendguard.platform;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant provisioning and lifecycle (05 section 5, 10 section 3.2). Every change is audited in the same transaction. */
@Service
public class TenantLifecycleService {

    private static final Pattern SLUG = Pattern.compile("[a-z0-9-]{3,63}");
    private static final Map<String, String> SORTS = Map.of("slug", "slug", "displayName", "display_name", "createdAt", "created_at",
            "status", "status");
    private static final String SELECT = """
            SELECT id, slug, display_name, status, default_currency, time_zone, status_changed_at, created_at, row_version FROM tenant""";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public TenantLifecycleService(JdbcClient jdbc, AuditService audit, IdGenerator ids, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public TenantView provision(UUID actorUserId, ProvisionTenantCommand c) {
        List<FieldError> errors = new ArrayList<>();
        if (c.slug() == null || !SLUG.matcher(c.slug()).matches()) {
            errors.add(new FieldError("slug", "INVALID_FORMAT", "Slug must be 3-63 characters of a-z, 0-9 and hyphen."));
        }
        if (c.displayName() == null || c.displayName().isBlank() || c.displayName().length() > 200) {
            errors.add(new FieldError("displayName", "INVALID_FORMAT", "Display name is required (max 200 characters)."));
        }
        if (c.defaultCurrency() == null || jdbc.sql("SELECT COUNT(*) FROM currency WHERE code = :c").param("c", c.defaultCurrency())
                .query(Integer.class).single() == 0) {
            errors.add(new FieldError("defaultCurrency", "UNSUPPORTED_CURRENCY", "Unsupported currency."));
        }
        if (c.timeZone() == null || !ZoneId.getAvailableZoneIds().contains(c.timeZone())) {
            errors.add(new FieldError("timeZone", "INVALID_FORMAT", "Unknown IANA time zone."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        UUID id = ids.newId();
        LocalDateTime now = Wire.utc(clock);
        try {
            jdbc.sql("""
                            INSERT INTO tenant (id, slug, display_name, status, default_currency, time_zone, status_changed_at, created_at, updated_at)
                            VALUES (:id, :slug, :name, 'ACTIVE', :cur, :tz, :now, :now, :now)""")
                    .param("id", id).param("slug", c.slug()).param("name", c.displayName().trim()).param("cur", c.defaultCurrency())
                    .param("tz", c.timeZone()).param("now", now).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A tenant with this slug already exists.");
        }
        int order = 1;
        for (String[] g : new String[][]{{"STAFF", "Staff"}, {"MANAGER", "Manager"}, {"EXECUTIVE", "Executive"}}) {
            jdbc.sql("INSERT INTO employee_role (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :n, :o)")
                    .param("t", id).param("c", g[0]).param("n", g[1]).param("o", order++).update();
        }
        order = 1;
        for (String[] g : new String[][]{{"HOTEL", "Hotel"}, {"MEALS", "Meals"}, {"AIRFARE", "Airfare"},
                {"GROUND_TRANSPORT", "Ground transport"}, {"OFFICE_SUPPLIES", "Office supplies"}, {"OTHER", "Other"}}) {
            jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :n, :o)")
                    .param("t", id).param("c", g[0]).param("n", g[1]).param("o", order++).update();
        }
        audit.record(AuditEntry.user(id, actorUserId, "TENANT", id, "TENANT_CREATED").after(snapshot(c.slug(), c.displayName().trim(),
                "ACTIVE", c.defaultCurrency(), c.timeZone())));
        return get(id).orElseThrow();
    }

    public java.util.Optional<TenantView> get(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query((rs, i) -> view(rs)).optional();
    }

    public PageResponse<TenantView> list(String status, String q, Integer page, Integer size, String sort) {
        int p = Params.page(page);
        int s = Params.size(size);
        String order = Params.orderBy(sort, SORTS, "created_at DESC") + ", id";
        List<String> where = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        if (status != null && !status.isBlank()) {
            where.add("status IN (:status)");
            params.put("status", Params.csv(status));
        }
        if (q != null && !q.isBlank()) {
            where.add("(slug LIKE :q ESCAPE '\\' OR display_name LIKE :q ESCAPE '\\')");
            params.put("q", "%" + q.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[") + "%");
        }
        String w = where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where);
        JdbcClient.StatementSpec count = jdbc.sql("SELECT COUNT(*) FROM tenant" + w);
        JdbcClient.StatementSpec rows = jdbc.sql(SELECT + w + " ORDER BY " + order + " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY")
                .param("off", p * s).param("size", s);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            count = count.param(e.getKey(), e.getValue());
            rows = rows.param(e.getKey(), e.getValue());
        }
        long total = count.query(Long.class).single();
        return PageResponse.of(rows.query((rs, i) -> view(rs)).list(), p, s, total);
    }

    @Transactional
    public TenantView rename(UUID actor, UUID id, String displayName, String expectedVersion) {
        TenantView cur = load(id, expectedVersion);
        if (displayName == null || displayName.isBlank() || displayName.length() > 200) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("displayName", "INVALID_FORMAT", "Display name is required (max 200 characters).")), Map.of());
        }
        update(cur, "display_name = :name, updated_at = :now", Map.of("name", displayName.trim()));
        audit.record(AuditEntry.user(id, actor, "TENANT", id, "TENANT_UPDATED")
                .before(Map.of("displayName", cur.displayName())).after(Map.of("displayName", displayName.trim())));
        return get(id).orElseThrow();
    }

    @Transactional
    public TenantView suspend(UUID actor, UUID id, String reason, String expectedVersion) {
        TenantView cur = load(id, expectedVersion);
        if (!"ACTIVE".equals(cur.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "The tenant is already suspended.");
        }
        update(cur, "status = 'SUSPENDED', status_changed_at = :now, updated_at = :now", Map.of());
        audit.record(AuditEntry.user(id, actor, "TENANT", id, "TENANT_SUSPENDED").before(Map.of("status", "ACTIVE"))
                .after(Map.of("status", "SUSPENDED")).details(reason == null ? null : Map.of("reason", reason)));
        return get(id).orElseThrow();
    }

    @Transactional
    public TenantView reactivate(UUID actor, UUID id, String expectedVersion) {
        TenantView cur = load(id, expectedVersion);
        if (!"SUSPENDED".equals(cur.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "The tenant is not suspended.");
        }
        update(cur, "status = 'ACTIVE', status_changed_at = :now, updated_at = :now", Map.of());
        audit.record(AuditEntry.user(id, actor, "TENANT", id, "TENANT_REACTIVATED").before(Map.of("status", "SUSPENDED"))
                .after(Map.of("status", "ACTIVE")));
        return get(id).orElseThrow();
    }

    private TenantView load(UUID id, String expectedVersion) {
        TenantView cur = get(id).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
        if (expectedVersion == null || !expectedVersion.equals(cur.version())) {
            throw stale(cur.version());
        }
        return cur;
    }

    private void update(TenantView cur, String set, Map<String, Object> extra) {
        JdbcClient.StatementSpec spec = jdbc.sql("UPDATE tenant SET " + set + " WHERE id = :id AND row_version = :rv")
                .param("id", cur.id()).param("rv", Rows.decodeRowVersion(cur.version())).param("now", Wire.utc(clock));
        for (Map.Entry<String, Object> e : extra.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        if (spec.update() == 0) {
            throw stale(get(cur.id()).map(TenantView::version).orElse(null));
        }
    }

    private static ApiException stale(String current) {
        return new ApiException(ErrorCode.STALE_VERSION, "The tenant was modified by someone else.", List.of(),
                current == null ? Map.of() : Map.of("currentVersion", current));
    }

    private static Map<String, Object> snapshot(String slug, String name, String status, String cur, String tz) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("slug", slug);
        m.put("displayName", name);
        m.put("status", status);
        m.put("defaultCurrency", cur);
        m.put("timeZone", tz);
        return m;
    }

    private static TenantView view(ResultSet rs) throws SQLException {
        String status = rs.getString("status");
        return new TenantView(Rows.uuid(rs, "id"), rs.getString("slug"), rs.getString("display_name"), status,
                rs.getString("default_currency"), rs.getString("time_zone"), Rows.rowVersion(rs, "row_version"),
                Wire.ts(Rows.ts(rs, "created_at")), "SUSPENDED".equals(status) ? Wire.ts(Rows.ts(rs, "status_changed_at")) : null);
    }
}
