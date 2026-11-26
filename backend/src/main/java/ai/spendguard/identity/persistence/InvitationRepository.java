package ai.spendguard.identity.persistence;

import ai.spendguard.shared.db.Rows;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** membership_invitation rows. Only the SHA-256 of a token is ever stored (05 section 3.7.4). */
@Repository
public class InvitationRepository {

    public record Invitation(UUID id, UUID tenantId, UUID membershipId, String emailNormalized, LocalDateTime expiresAt,
                             LocalDateTime consumedAt, LocalDateTime revokedAt, int failedAttempts, String membershipStatus,
                             String displayName) {}

    private final JdbcClient jdbc;

    public InvitationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID tenantId, UUID membershipId, String emailNormalized, String displayName, String tokenHash,
                       LocalDateTime expiresAt, UUID issuedBy, LocalDateTime now) {
        jdbc.sql("""
                        INSERT INTO membership_invitation (id, tenant_id, membership_id, email_normalized, display_name, token_hash,
                                                           expires_at, issued_by_user_id, created_at)
                        VALUES (:id, :t, :m, :email, :name, :hash, :exp, :by, :now)""")
                .param("id", id).param("t", tenantId).param("m", membershipId).param("email", emailNormalized).param("name", displayName)
                .param("hash", tokenHash).param("exp", expiresAt).param("by", issuedBy).param("now", now).update();
    }

    /** Revokes the open invitation of a membership (if any). Returns the number of rows revoked (0 or 1). */
    public int revokeOpen(UUID tenantId, UUID membershipId, LocalDateTime now) {
        return jdbc.sql("""
                        UPDATE membership_invitation SET revoked_at = :now
                        WHERE tenant_id = :t AND membership_id = :m AND consumed_at IS NULL AND revoked_at IS NULL""")
                .param("t", tenantId).param("m", membershipId).param("now", now).update();
    }

    /** Revokes every open invitation addressed to an email, across tenants (platform credential reset, 05 section 3.7.5). */
    public int revokeOpenForEmail(String emailNormalized, LocalDateTime now) {
        return jdbc.sql("""
                        UPDATE membership_invitation SET revoked_at = :now
                        WHERE email_normalized = :e AND consumed_at IS NULL AND revoked_at IS NULL""")
                .param("e", emailNormalized).param("now", now).update();
    }

    public Optional<Invitation> findByTokenHash(String tokenHash) {
        return jdbc.sql("""
                        SELECT i.id, i.tenant_id, i.membership_id, i.email_normalized, i.expires_at, i.consumed_at, i.revoked_at,
                               i.failed_attempts, m.status AS mstatus, i.display_name
                        FROM membership_invitation i JOIN membership m ON m.tenant_id = i.tenant_id AND m.id = i.membership_id
                        WHERE i.token_hash = :h""")
                .param("h", tokenHash)
                .query((rs, n) -> new Invitation(Rows.uuid(rs, "id"), Rows.uuid(rs, "tenant_id"), Rows.uuid(rs, "membership_id"),
                        rs.getString("email_normalized"), Rows.ts(rs, "expires_at"), Rows.ts(rs, "consumed_at"), Rows.ts(rs, "revoked_at"),
                        rs.getInt("failed_attempts"), rs.getString("mstatus"), rs.getString("display_name")))
                .optional();
    }

    /** Conditional single-use consume (05 section 3.7.1). True only for the one caller that changed a row. */
    public boolean consume(UUID id, LocalDateTime now) {
        return jdbc.sql("""
                        UPDATE membership_invitation SET consumed_at = :now
                        WHERE id = :id AND consumed_at IS NULL AND revoked_at IS NULL AND expires_at > :now AND failed_attempts < 5""")
                .param("id", id).param("now", now).update() == 1;
    }

    /** Returns the new failure count. */
    public int incrementFailed(UUID id) {
        return jdbc.sql("UPDATE membership_invitation SET failed_attempts = failed_attempts + 1 OUTPUT inserted.failed_attempts WHERE id = :id")
                .param("id", id).query(Integer.class).optional().orElse(0);
    }

    public Optional<LocalDateTime> openExpiry(UUID tenantId, UUID membershipId) {
        return jdbc.sql("""
                        SELECT expires_at FROM membership_invitation
                        WHERE tenant_id = :t AND membership_id = :m AND consumed_at IS NULL AND revoked_at IS NULL""")
                .param("t", tenantId).param("m", membershipId).query((rs, n) -> Rows.ts(rs, "expires_at")).optional();
    }
}
