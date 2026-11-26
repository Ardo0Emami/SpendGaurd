package ai.spendguard.identity.persistence;

import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Memberships, their roles and the per-request access read. Every method takes the tenant id (05 section 8, L4). */
@Repository
public class MembershipRepository {

    /** Result of the single per-request read of 05 section 5. */
    public record Access(TenantContext context, boolean tenantActive) {}

    public record MembershipRow(UUID id, UUID userId, String status, UUID orgUnitId, String employeeRole, long version,
                                LocalDateTime createdAt, String email, String displayName, String invitationStatus,
                                LocalDateTime invitationExpiresAt, List<String> roles) {}

    public record MeMembership(UUID tenantId, String slug, String displayName, String tenantStatus, String timeZone,
                               String defaultCurrency, UUID membershipId, List<String> roles) {}

    private static final String ROW_SELECT = """
            SELECT m.id, m.user_id, m.status, m.org_unit_id, m.employee_role_code, m.version, m.created_at,
                   COALESCE(u.email, i.email_normalized) AS email,
                   COALESCE(u.display_name, i.display_name, i.email_normalized) AS display_name,
                   i.expires_at AS inv_expires, i.revoked_at AS inv_revoked, i.consumed_at AS inv_consumed, i.failed_attempts AS inv_failed,
                   i.expires_at AS inv_present
            FROM membership m
            LEFT JOIN user_account u ON u.id = m.user_id
            OUTER APPLY (SELECT TOP 1 x.email_normalized, x.display_name, x.expires_at, x.revoked_at, x.consumed_at, x.failed_attempts
                         FROM membership_invitation x WHERE x.tenant_id = m.tenant_id AND x.membership_id = m.id
                         ORDER BY CASE WHEN x.consumed_at IS NULL AND x.revoked_at IS NULL THEN 0 ELSE 1 END, x.created_at DESC, x.id DESC) i
            """;

    private static final Map<String, String> SORTS = Map.of(
            "displayName", "COALESCE(u.display_name, i.display_name, i.email_normalized)",
            "status", "m.status", "createdAt", "m.created_at");

    private final JdbcClient jdbc;

    public MembershipRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One read: ACTIVE membership of the user in the tenant, tenant metadata and roles. Empty = no access (404). */
    public Optional<Access> loadAccess(UUID userId, UUID tenantId) {
        record Line(UUID tid, String slug, String name, String tstatus, String cur, String tz, UUID mid, UUID ou, String grade, String role) {}
        List<Line> lines = jdbc.sql("""
                        SELECT t.id AS tid, t.slug, t.display_name, t.status AS tstatus, t.default_currency, t.time_zone,
                               m.id AS mid, m.org_unit_id, m.employee_role_code, r.role
                        FROM tenant t
                        JOIN membership m ON m.tenant_id = t.id AND m.user_id = :u AND m.status = 'ACTIVE'
                        LEFT JOIN membership_role r ON r.membership_id = m.id
                        WHERE t.id = :t""")
                .param("u", userId).param("t", tenantId)
                .query((rs, i) -> new Line(Rows.uuid(rs, "tid"), rs.getString("slug"), rs.getString("display_name"), rs.getString("tstatus"),
                        rs.getString("default_currency"), rs.getString("time_zone"), Rows.uuid(rs, "mid"), Rows.uuid(rs, "org_unit_id"),
                        rs.getString("employee_role_code"), rs.getString("role"))).list();
        if (lines.isEmpty()) {
            return Optional.empty();
        }
        Line f = lines.get(0);
        Set<AppRole> roles = EnumSet.noneOf(AppRole.class);
        lines.stream().map(Line::role).filter(r -> r != null).forEach(r -> roles.add(AppRole.valueOf(r)));
        TenantContext ctx = new TenantContext(f.tid(), f.slug(), f.name(), ZoneId.of(f.tz()), f.cur(), userId, f.mid(), Set.copyOf(roles),
                f.ou(), f.grade());
        return Optional.of(new Access(ctx, "ACTIVE".equals(f.tstatus())));
    }

    /** All ACTIVE memberships of a user for {@code GET /me}; suspended tenants are included so the UI can show them disabled. */
    public List<MeMembership> activeMembershipsOf(UUID userId) {
        record Line(MeMembership base, String role) {}
        List<Line> lines = jdbc.sql("""
                        SELECT t.id AS tid, t.slug, t.display_name, t.status AS tstatus, t.default_currency, t.time_zone, m.id AS mid, r.role
                        FROM membership m JOIN tenant t ON t.id = m.tenant_id
                        LEFT JOIN membership_role r ON r.membership_id = m.id
                        WHERE m.user_id = :u AND m.status = 'ACTIVE' ORDER BY t.display_name, t.id""")
                .param("u", userId)
                .query((rs, i) -> new Line(new MeMembership(Rows.uuid(rs, "tid"), rs.getString("slug"), rs.getString("display_name"),
                        rs.getString("tstatus"), rs.getString("time_zone"), rs.getString("default_currency"), Rows.uuid(rs, "mid"),
                        new ArrayList<>()), rs.getString("role"))).list();
        Map<UUID, MeMembership> byId = new LinkedHashMap<>();
        for (Line l : lines) {
            MeMembership m = byId.computeIfAbsent(l.base().membershipId(), k -> l.base());
            if (l.role() != null) {
                m.roles().add(l.role());
            }
        }
        return new ArrayList<>(byId.values());
    }

    public Optional<MembershipRow> find(UUID tenantId, UUID membershipId, LocalDateTime now) {
        List<MembershipRow> rows = jdbc.sql(ROW_SELECT + " WHERE m.tenant_id = :t AND m.id = :id")
                .param("t", tenantId).param("id", membershipId).query((rs, i) -> row(rs, now)).list();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(withRoles(tenantId, rows).get(0));
    }

    /** Takes an update lock on the membership row (under RCSI a plain read would not serialize concurrent admin changes). */
    public Optional<MembershipRow> findForUpdate(UUID tenantId, UUID membershipId, LocalDateTime now) {
        Integer locked = jdbc.sql("SELECT COUNT(*) FROM membership WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", membershipId).query(Integer.class).single();
        return locked == 0 ? Optional.empty() : find(tenantId, membershipId, now);
    }

    public PageResponse<MembershipRow> list(UUID tenantId, List<String> status, String role, UUID orgUnitId, boolean orgUnitGiven, String q,
                                            Integer page, Integer size, String sort, LocalDateTime now) {
        int p = Params.page(page);
        int s = Params.size(size);
        List<String> where = new ArrayList<>(List.of("m.tenant_id = :t"));
        Map<String, Object> params = new HashMap<>();
        params.put("t", tenantId);
        if (!status.isEmpty()) {
            where.add("m.status IN (:status)");
            params.put("status", status);
        }
        if (role != null && !role.isBlank()) {
            where.add("EXISTS (SELECT 1 FROM membership_role rr WHERE rr.membership_id = m.id AND rr.role = :role)");
            params.put("role", role);
        }
        if (orgUnitGiven) {
            where.add("m.org_unit_id = :ou");
            params.put("ou", orgUnitId); // malformed id: null matches nothing
        }
        if (q != null && !q.isBlank()) {
            where.add("(COALESCE(u.email, i.email_normalized) LIKE :q ESCAPE '\\' OR COALESCE(u.display_name, i.display_name) LIKE :q ESCAPE '\\')");
            params.put("q", "%" + q.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[") + "%");
        }
        String w = " WHERE " + String.join(" AND ", where);
        String order = Params.orderBy(sort, SORTS, SORTS.get("displayName") + " ASC") + ", m.id";
        JdbcClient.StatementSpec count = jdbc.sql("SELECT COUNT(*) FROM membership m LEFT JOIN user_account u ON u.id = m.user_id "
                + "OUTER APPLY (SELECT TOP 1 x.email_normalized, x.display_name FROM membership_invitation x WHERE x.tenant_id = m.tenant_id "
                + "AND x.membership_id = m.id ORDER BY x.created_at DESC, x.id DESC) i" + w);
        JdbcClient.StatementSpec rows = jdbc.sql(ROW_SELECT + w + " ORDER BY " + order + " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY")
                .param("off", p * s).param("size", s);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            count = count.param(e.getKey(), e.getValue());
            rows = rows.param(e.getKey(), e.getValue());
        }
        long total = count.query(Long.class).single();
        List<MembershipRow> items = rows.query((rs, i) -> row(rs, now)).list();
        return PageResponse.of(withRoles(tenantId, items), p, s, total);
    }

    public List<String> rolesOf(UUID tenantId, UUID membershipId) {
        return jdbc.sql("SELECT role FROM membership_role WHERE tenant_id = :t AND membership_id = :m ORDER BY role")
                .param("t", tenantId).param("m", membershipId).query(String.class).list();
    }

    public void addRole(UUID tenantId, UUID membershipId, String role, LocalDateTime now, UUID grantedBy) {
        jdbc.sql("INSERT INTO membership_role (tenant_id, membership_id, role, granted_at, granted_by_user_id) VALUES (:t, :m, :r, :now, :by)")
                .param("t", tenantId).param("m", membershipId).param("r", role).param("now", now).param("by", grantedBy).update();
    }

    public void removeRole(UUID tenantId, UUID membershipId, String role) {
        jdbc.sql("DELETE FROM membership_role WHERE tenant_id = :t AND membership_id = :m AND role = :r")
                .param("t", tenantId).param("m", membershipId).param("r", role).update();
    }

    /**
     * Other ACTIVE TENANT_ADMIN memberships than the given one, read with a locking read of the admin set (05 section 7): together
     * with the per-tenant applock taken by the caller two admins cannot remove each other concurrently.
     */
    public int otherActiveAdmins(UUID tenantId, UUID excludingMembershipId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM membership_role r WITH (UPDLOCK, READCOMMITTEDLOCK)
                        JOIN membership m WITH (READCOMMITTEDLOCK) ON m.tenant_id = r.tenant_id AND m.id = r.membership_id
                        WHERE r.tenant_id = :t AND r.role = 'TENANT_ADMIN' AND m.status = 'ACTIVE' AND m.id <> :ex""")
                .param("t", tenantId).param("ex", excludingMembershipId).query(Integer.class).single();
    }

    public void insertInvited(UUID tenantId, UUID id, UUID orgUnitId, String employeeRole, LocalDateTime now) {
        jdbc.sql("""
                        INSERT INTO membership (id, tenant_id, user_id, org_unit_id, employee_role_code, status, version, created_at, updated_at)
                        VALUES (:id, :t, NULL, :ou, :grade, 'INVITED', 0, :now, :now)""")
                .param("id", id).param("t", tenantId).param("ou", orgUnitId).param("grade", employeeRole).param("now", now).update();
    }

    /** Version-checked update; {@code set} must not touch {@code version} (it is incremented here). False = stale. */
    public boolean update(UUID tenantId, UUID membershipId, long expectedVersion, String set, Map<String, Object> params, LocalDateTime now) {
        JdbcClient.StatementSpec spec = jdbc.sql("UPDATE membership SET " + set + ", version = version + 1, updated_at = :now "
                        + "WHERE tenant_id = :t AND id = :id AND version = :ver")
                .param("t", tenantId).param("id", membershipId).param("ver", expectedVersion).param("now", now);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec.update() == 1;
    }

    /** INVITED -> ACTIVE bound to the redeeming account. False when the membership is no longer INVITED. */
    public boolean activate(UUID tenantId, UUID membershipId, UUID userId, LocalDateTime now) {
        return jdbc.sql("""
                        UPDATE membership SET user_id = :u, status = 'ACTIVE', version = version + 1, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND status = 'INVITED'""")
                .param("u", userId).param("t", tenantId).param("id", membershipId).param("now", now).update() == 1;
    }

    /** Is there already a membership (any status) for this email in this tenant? Account existence elsewhere is never consulted. */
    public boolean emailHasMembership(UUID tenantId, String emailNormalized) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM membership m
                        WHERE m.tenant_id = :t AND (
                            EXISTS (SELECT 1 FROM user_account u WHERE u.id = m.user_id AND u.email_normalized = :e)
                            OR EXISTS (SELECT 1 FROM membership_invitation i WHERE i.tenant_id = m.tenant_id AND i.membership_id = m.id
                                       AND i.email_normalized = :e AND m.status = 'INVITED'))""")
                .param("t", tenantId).param("e", emailNormalized).query(Integer.class).single() > 0;
    }

    public boolean employeeRoleActive(UUID tenantId, String code) {
        return jdbc.sql("SELECT COUNT(*) FROM employee_role WHERE tenant_id = :t AND code = :c AND is_active = 1")
                .param("t", tenantId).param("c", code).query(Integer.class).single() > 0;
    }

    public boolean orgUnitActive(UUID tenantId, UUID orgUnitId) {
        return jdbc.sql("SELECT COUNT(*) FROM org_unit WHERE tenant_id = :t AND id = :o AND is_active = 1")
                .param("t", tenantId).param("o", orgUnitId).query(Integer.class).single() > 0;
    }

    private List<MembershipRow> withRoles(UUID tenantId, List<MembershipRow> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        Map<UUID, List<String>> roles = new HashMap<>();
        jdbc.sql("SELECT membership_id, role FROM membership_role WHERE tenant_id = :t AND membership_id IN (:ids) ORDER BY role")
                .param("t", tenantId).param("ids", rows.stream().map(MembershipRow::id).toList())
                .query((rs, i) -> {
                    roles.computeIfAbsent(Rows.uuid(rs, "membership_id"), k -> new ArrayList<>()).add(rs.getString("role"));
                    return 1;
                }).list();
        return rows.stream().map(r -> new MembershipRow(r.id(), r.userId(), r.status(), r.orgUnitId(), r.employeeRole(), r.version(),
                r.createdAt(), r.email(), r.displayName(), r.invitationStatus(), r.invitationExpiresAt(),
                roles.getOrDefault(r.id(), List.of()))).toList();
    }

    private static MembershipRow row(ResultSet rs, LocalDateTime now) throws SQLException {
        String status = rs.getString("status");
        LocalDateTime expires = Rows.ts(rs, "inv_expires");
        String inv = null;
        if ("INVITED".equals(status) && expires != null && Rows.ts(rs, "inv_consumed") == null) {
            inv = Rows.ts(rs, "inv_revoked") != null ? "REVOKED" : rs.getInt("inv_failed") >= 5 ? "LOCKED"
                    : !expires.isAfter(now) ? "EXPIRED" : "VALID";
        }
        return new MembershipRow(Rows.uuid(rs, "id"), Rows.uuid(rs, "user_id"), status, Rows.uuid(rs, "org_unit_id"),
                rs.getString("employee_role_code"), rs.getLong("version"), Rows.ts(rs, "created_at"), rs.getString("email"),
                rs.getString("display_name"), inv, "INVITED".equals(status) ? expires : null, List.of());
    }
}
