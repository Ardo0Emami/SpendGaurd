package ai.spendguard.identity.orgunit;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Org units (tree, unique names per parent) and the tenant's employee-grade list (10 section 3.3). All queries carry the tenant id. */
@Service
public class OrgUnitService {

    public record OrgUnit(UUID id, String name, UUID parentId, String version, List<OrgUnit> children) {
        OrgUnit withChildren(List<OrgUnit> c) {
            return new OrgUnit(id, name, parentId, version, c);
        }
    }

    private static final Pattern GRADE = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public OrgUnitService(JdbcClient jdbc, AuditService audit, IdGenerator ids, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    public List<OrgUnit> tree(UUID tenantId) {
        List<OrgUnit> flat = jdbc.sql("SELECT id, name, parent_id, row_version FROM org_unit WHERE tenant_id = :t AND is_active = 1 ORDER BY name, id")
                .param("t", tenantId).query((rs, i) -> new OrgUnit(Rows.uuid(rs, "id"), rs.getString("name"), Rows.uuid(rs, "parent_id"),
                        Rows.rowVersion(rs, "row_version"), null)).list();
        Map<UUID, List<OrgUnit>> byParent = new LinkedHashMap<>();
        flat.forEach(u -> byParent.computeIfAbsent(u.parentId(), k -> new ArrayList<>()).add(u));
        return build(null, byParent);
    }

    private static List<OrgUnit> build(UUID parent, Map<UUID, List<OrgUnit>> byParent) {
        return byParent.getOrDefault(parent, List.of()).stream().map(u -> u.withChildren(build(u.id(), byParent))).toList();
    }

    public PageResponse<OrgUnit> list(UUID tenantId, UUID parentId, boolean parentGiven, Integer page, Integer size) {
        int p = Params.page(page);
        int s = Params.size(size);
        String where = "tenant_id = :t AND is_active = 1" + (parentGiven ? " AND parent_id = :p" : "");
        JdbcClient.StatementSpec count = jdbc.sql("SELECT COUNT(*) FROM org_unit WHERE " + where).param("t", tenantId);
        JdbcClient.StatementSpec rows = jdbc.sql("SELECT id, name, parent_id, row_version FROM org_unit WHERE " + where
                + " ORDER BY name, id OFFSET :off ROWS FETCH NEXT :size ROWS ONLY").param("t", tenantId).param("off", p * s).param("size", s);
        if (parentGiven) {
            count = count.param("p", parentId);
            rows = rows.param("p", parentId);
        }
        return PageResponse.of(rows.query((rs, i) -> map(rs)).list(), p, s, count.query(Long.class).single());
    }

    public OrgUnit get(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT id, name, parent_id, row_version FROM org_unit WHERE tenant_id = :t AND id = :id AND is_active = 1")
                .param("t", tenantId).param("id", id).query((rs, i) -> map(rs)).optional().orElseThrow(OrgUnitService::notFound);
    }

    @Transactional
    public OrgUnit create(UUID tenantId, UUID actor, String name, UUID parentId) {
        String n = validName(name);
        requireParent(tenantId, parentId);
        UUID id = ids.newId();
        var now = Wire.utc(clock);
        try {
            jdbc.sql("INSERT INTO org_unit (id, tenant_id, parent_id, name, created_at, updated_at) VALUES (:id, :t, :p, :n, :now, :now)")
                    .param("id", id).param("t", tenantId).param("p", parentId).param("n", n).param("now", now).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "An organisation unit with this name already exists under the same parent.");
        }
        audit.record(AuditEntry.user(tenantId, actor, "ORG_UNIT", id, "ORG_UNIT_CREATED")
                .after(orgSnapshot(n, parentId)));
        return get(tenantId, id);
    }

    @Transactional
    public OrgUnit update(UUID tenantId, UUID actor, UUID id, String name, UUID parentId, String expectedVersion) {
        OrgUnit cur = get(tenantId, id);
        String n = validName(name);
        if (!cur.version().equals(expectedVersion)) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The organisation unit was modified by someone else.", List.of(),
                    Map.of("currentVersion", cur.version()));
        }
        requireParent(tenantId, parentId);
        if (parentId != null && (parentId.equals(id) || isDescendant(tenantId, id, parentId))) {
            throw new ApiException(ErrorCode.ORG_UNIT_CYCLE, "An organisation unit cannot be moved under itself or its descendants.");
        }
        int rows;
        try {
            rows = jdbc.sql("UPDATE org_unit SET name = :n, parent_id = :p, updated_at = :now WHERE tenant_id = :t AND id = :id AND row_version = :rv")
                    .param("n", n).param("p", parentId).param("now", Wire.utc(clock)).param("t", tenantId).param("id", id)
                    .param("rv", Rows.decodeRowVersion(expectedVersion)).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "An organisation unit with this name already exists under the same parent.");
        }
        if (rows == 0) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The organisation unit was modified by someone else.", List.of(),
                    Map.of("currentVersion", get(tenantId, id).version()));
        }
        audit.record(AuditEntry.user(tenantId, actor, "ORG_UNIT", id, "ORG_UNIT_UPDATED")
                .before(orgSnapshot(cur.name(), cur.parentId())).after(orgSnapshot(n, parentId)));
        return get(tenantId, id);
    }

    /** DELETE is a soft delete (the application login has no DELETE on org_unit, 04 section 5). */
    @Transactional
    public void delete(UUID tenantId, UUID actor, UUID id) {
        get(tenantId, id);
        Integer children = jdbc.sql("SELECT COUNT(*) FROM org_unit WHERE tenant_id = :t AND parent_id = :id AND is_active = 1")
                .param("t", tenantId).param("id", id).query(Integer.class).single();
        Integer members = jdbc.sql("SELECT COUNT(*) FROM membership WHERE tenant_id = :t AND org_unit_id = :id")
                .param("t", tenantId).param("id", id).query(Integer.class).single();
        if (children > 0 || members > 0) {
            throw new ApiException(ErrorCode.ORG_UNIT_NOT_EMPTY, "The organisation unit still has child units or members.");
        }
        jdbc.sql("UPDATE org_unit SET is_active = 0, updated_at = :now WHERE tenant_id = :t AND id = :id")
                .param("now", Wire.utc(clock)).param("t", tenantId).param("id", id).update();
        audit.record(AuditEntry.user(tenantId, actor, "ORG_UNIT", id, "ORG_UNIT_DELETED").after(Map.of("active", false)));
    }

    // ------------------------------------------------------------------------------------------------ employee grades

    /** Active grade codes in display order plus the opaque list version. */
    public Map<String, Object> employeeRoles(UUID tenantId) {
        List<String> codes = activeCodes(tenantId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("codes", codes);
        m.put("version", versionOf(codes));
        return m;
    }

    /** Full replacement of the grade list; removal is refused while a membership or policy rule references the code. */
    @Transactional
    public Map<String, Object> replaceEmployeeRoles(UUID tenantId, UUID actor, List<String> wanted, String expectedVersion) {
        List<FieldError> errors = new ArrayList<>();
        if (wanted == null || wanted.isEmpty() || wanted.stream().anyMatch(c -> c == null || !GRADE.matcher(c).matches())) {
            errors.add(new FieldError("codes", "INVALID_FORMAT", "Codes must match ^[A-Z][A-Z0-9_]{1,31}$ and not be empty."));
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        List<String> current = activeCodes(tenantId);
        if (!versionOf(current).equals(expectedVersion)) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The list was modified by someone else.", List.of(), Map.of("currentVersion", versionOf(current)));
        }
        List<String> target = wanted.stream().distinct().toList();
        for (String code : current) {
            if (!target.contains(code)) {
                Integer used = jdbc.sql("""
                                SELECT (SELECT COUNT(*) FROM membership WHERE tenant_id = :t AND employee_role_code = :c)
                                     + (SELECT COUNT(*) FROM policy_rule WHERE tenant_id = :t AND employee_role_code = :c)""")
                        .param("t", tenantId).param("c", code).query(Integer.class).single();
                if (used > 0) {
                    throw new ApiException(ErrorCode.CATEGORY_IN_USE, "An employee role that is still referenced cannot be removed.");
                }
                jdbc.sql("UPDATE employee_role SET is_active = 0 WHERE tenant_id = :t AND code = :c").param("t", tenantId).param("c", code).update();
            }
        }
        int order = 1;
        for (String code : target) {
            // reactivates a previously removed code, or adds a new one (DELETE is denied, rows are kept forever)
            int upd = jdbc.sql("UPDATE employee_role SET is_active = 1, sort_order = :o WHERE tenant_id = :t AND code = :c")
                    .param("o", order).param("t", tenantId).param("c", code).update();
            if (upd == 0) {
                jdbc.sql("INSERT INTO employee_role (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :n, :o)")
                        .param("t", tenantId).param("c", code).param("n", display(code)).param("o", order).update();
            }
            order++;
        }
        audit.record(AuditEntry.user(tenantId, actor, "EMPLOYEE_ROLE", tenantId, "EMPLOYEE_ROLES_UPDATED")
                .before(Map.of("codes", current)).after(Map.of("codes", target)));
        return employeeRoles(tenantId);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private List<String> activeCodes(UUID tenantId) {
        return jdbc.sql("SELECT code FROM employee_role WHERE tenant_id = :t AND is_active = 1 ORDER BY sort_order, code")
                .param("t", tenantId).query(String.class).list();
    }

    private static String versionOf(List<String> codes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(String.join(",", codes).getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String display(String code) {
        String lower = code.toLowerCase().replace('_', ' ');
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    private boolean isDescendant(UUID tenantId, UUID ancestor, UUID candidate) {
        return jdbc.sql("""
                        WITH d AS (SELECT id FROM org_unit WHERE tenant_id = :t AND parent_id = :a
                                   UNION ALL SELECT o.id FROM org_unit o JOIN d ON o.parent_id = d.id WHERE o.tenant_id = :t)
                        SELECT COUNT(*) FROM d WHERE id = :c""")
                .param("t", tenantId).param("a", ancestor).param("c", candidate).query(Integer.class).single() > 0;
    }

    private void requireParent(UUID tenantId, UUID parentId) {
        if (parentId != null && jdbc.sql("SELECT COUNT(*) FROM org_unit WHERE tenant_id = :t AND id = :p AND is_active = 1")
                .param("t", tenantId).param("p", parentId).query(Integer.class).single() == 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("parentId", "UNKNOWN_REFERENCE", "Unknown organisation unit.")), Map.of());
        }
    }

    private static String validName(String name) {
        if (name == null || name.isBlank() || name.trim().length() > 150) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("name", "INVALID_FORMAT", "Name is required (max 150 characters).")), Map.of());
        }
        return name.trim();
    }

    private static Map<String, Object> orgSnapshot(String name, UUID parent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("parentId", parent == null ? null : parent.toString());
        return m;
    }

    private static OrgUnit map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new OrgUnit(Rows.uuid(rs, "id"), rs.getString("name"), Rows.uuid(rs, "parent_id"), Rows.rowVersion(rs, "row_version"), null);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }
}
