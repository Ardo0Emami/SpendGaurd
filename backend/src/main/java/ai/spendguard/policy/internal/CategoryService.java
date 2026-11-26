package ai.spendguard.policy.internal;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.crypto.Sha256;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Expense categories of a tenant (10 section 3.3). The code is the identifier; rows are never deleted, only deactivated. */
@Service
class CategoryService {

    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");

    private final JdbcClient jdbc;
    private final AuditService audit;

    CategoryService(JdbcClient jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    List<Map<String, Object>> list(UUID tenantId, Boolean active) {
        String where = active == null ? "" : " AND is_active = :a";
        var q = jdbc.sql("SELECT code, display_name, sort_order, is_active FROM expense_category WHERE tenant_id = :t" + where
                + " ORDER BY sort_order, code").param("t", tenantId);
        if (active != null) {
            q = q.param("a", active);
        }
        return q.query((rs, i) -> view(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4))).list();
    }

    @Transactional
    Map<String, Object> create(UUID tenantId, UUID actor, String code, String displayName) {
        List<FieldError> errors = new java.util.ArrayList<>();
        if (code == null || !CODE.matcher(code).matches()) {
            errors.add(new FieldError("code", "INVALID_FORMAT", "Code must match ^[A-Z][A-Z0-9_]{1,31}$."));
        }
        if (displayName == null || displayName.isBlank() || displayName.length() > 100) {
            errors.add(new FieldError("displayName", "REQUIRED", "Display name is required (max 100 characters)."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        int order = jdbc.sql("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM expense_category WHERE tenant_id = :t")
                .param("t", tenantId).query(Integer.class).single();
        try {
            jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :n, :o)")
                    .param("t", tenantId).param("c", code).param("n", displayName.trim()).param("o", order).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A category with this code already exists.");
        }
        audit.record(AuditEntry.user(tenantId, actor, "CATEGORY", rid(tenantId, code), "CATEGORY_CREATED")
                .after(Map.of("code", code, "displayName", displayName.trim(), "active", true)));
        return get(tenantId, code);
    }

    @Transactional
    Map<String, Object> update(UUID tenantId, UUID actor, String code, String displayName, Boolean active, String expectedVersion) {
        Map<String, Object> cur = find(tenantId, code);
        if (displayName == null || displayName.isBlank() || displayName.length() > 100 || active == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("displayName", "REQUIRED", "displayName and active are required.")), Map.of());
        }
        if (!cur.get("version").equals(expectedVersion)) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The category was modified by someone else.", List.of(),
                    Map.of("currentVersion", cur.get("version")));
        }
        jdbc.sql("UPDATE expense_category SET display_name = :n, is_active = :a WHERE tenant_id = :t AND code = :c")
                .param("n", displayName.trim()).param("a", active).param("t", tenantId).param("c", code).update();
        audit.record(AuditEntry.user(tenantId, actor, "CATEGORY", rid(tenantId, code), "CATEGORY_UPDATED")
                .before(Map.of("displayName", cur.get("displayName"), "active", cur.get("active")))
                .after(Map.of("displayName", displayName.trim(), "active", active)));
        return get(tenantId, code);
    }

    private Map<String, Object> get(UUID tenantId, String code) {
        return find(tenantId, code);
    }

    private Map<String, Object> find(UUID tenantId, String code) {
        return jdbc.sql("SELECT code, display_name, sort_order, is_active FROM expense_category WHERE tenant_id = :t AND code = :c")
                .param("t", tenantId).param("c", code)
                .query((rs, i) -> view(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4))).optional()
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
    }

    private static Map<String, Object> view(String code, String name, int order, boolean active) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", code);
        m.put("code", code);
        m.put("displayName", name);
        m.put("active", active);
        m.put("version", Sha256.hex(name + "|" + active + "|" + order).substring(0, 16));
        return m;
    }

    private static UUID rid(UUID tenantId, String code) {
        return UUID.nameUUIDFromBytes((tenantId + ":" + code).getBytes(StandardCharsets.UTF_8));
    }
}
