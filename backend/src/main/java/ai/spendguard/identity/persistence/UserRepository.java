package ai.spendguard.identity.persistence;

import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.security.CurrentUser;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Global identity rows (user_account is not tenant-owned: the one place besides platform where tenant scoping does not apply). */
@Repository
public class UserRepository {

    public record UserRow(UUID id, String email, String emailNormalized, String displayName, String passwordHash,
                          boolean platformAdmin, boolean enabled) {
        public CurrentUser toCurrent() {
            return new CurrentUser(id, email, displayName, platformAdmin);
        }
    }

    private static final String SELECT = """
            SELECT id, email, email_normalized, display_name, password_hash, is_platform_admin, is_enabled FROM user_account""";

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRow> findByEmail(String emailNormalized) {
        return jdbc.sql(SELECT + " WHERE email_normalized = :e").param("e", emailNormalized).query(UserRepository::map).optional();
    }

    public Optional<UserRow> findById(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id").param("id", id).query(UserRepository::map).optional();
    }

    /** Fresh per-request read for the session guard: disabled accounts cannot authenticate (05 section 5). */
    public Optional<CurrentUser> findEnabled(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id AND is_enabled = 1").param("id", id).query(UserRepository::map).optional()
                .map(UserRow::toCurrent);
    }

    public void insert(UUID id, String email, String emailNormalized, String displayName, String passwordHash, boolean platformAdmin,
                       LocalDateTime now) {
        jdbc.sql("""
                        INSERT INTO user_account (id, email, email_normalized, display_name, password_hash, is_platform_admin,
                                                  password_changed_at, created_at, updated_at)
                        VALUES (:id, :email, :norm, :name, :hash, :admin, :now, :now, :now)""")
                .param("id", id).param("email", email).param("norm", emailNormalized).param("name", displayName)
                .param("hash", passwordHash).param("admin", platformAdmin).param("now", now).update();
    }

    public void setPlatformAdmin(UUID id, boolean admin, LocalDateTime now) {
        jdbc.sql("UPDATE user_account SET is_platform_admin = :a, updated_at = :now WHERE id = :id")
                .param("a", admin).param("now", now).param("id", id).update();
    }

    /** Stores the new hash and moves the previous one into the history (kept to the last 5 including the current, 05 section 3.3). */
    public void changePassword(UUID id, String oldHash, String newHash, LocalDateTime now) {
        if (oldHash != null) {
            jdbc.sql("INSERT INTO password_history (user_id, password_hash, created_at) VALUES (:u, :h, :now)")
                    .param("u", id).param("h", oldHash).param("now", now).update();
            jdbc.sql("""
                            DELETE FROM password_history WHERE user_id = :u AND id NOT IN
                                (SELECT TOP (4) id FROM password_history WHERE user_id = :u ORDER BY id DESC)""")
                    .param("u", id).update();
        }
        jdbc.sql("UPDATE user_account SET password_hash = :h, password_changed_at = :now, updated_at = :now WHERE id = :id")
                .param("h", newHash).param("now", now).param("id", id).update();
    }

    /** Parameter upgrade on login: same password, stronger hash; no history entry. */
    public void rehash(UUID id, String newHash) {
        jdbc.sql("UPDATE user_account SET password_hash = :h WHERE id = :id").param("h", newHash).param("id", id).update();
    }

    /** Previous hashes (up to 4) of the user; the current hash is compared separately. */
    public List<String> historyHashes(UUID id) {
        return jdbc.sql("SELECT TOP (4) password_hash FROM password_history WHERE user_id = :u ORDER BY id DESC")
                .param("u", id).query(String.class).list();
    }

    public int countPlatformAdminsLocking() {
        return jdbc.sql("SELECT COUNT(*) FROM user_account WITH (READCOMMITTEDLOCK) WHERE is_platform_admin = 1")
                .query(Integer.class).single();
    }

    public boolean anyPlatformAdmin() {
        return jdbc.sql("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1").query(Integer.class).single() > 0;
    }

    public List<UserRow> platformAdmins() {
        return jdbc.sql(SELECT + " WHERE is_platform_admin = 1 ORDER BY created_at, id").query(UserRepository::map).list();
    }

    private static UserRow map(ResultSet rs, int i) throws SQLException {
        return new UserRow(Rows.uuid(rs, "id"), rs.getString("email"), rs.getString("email_normalized"), rs.getString("display_name"),
                rs.getString("password_hash"), rs.getBoolean("is_platform_admin"), rs.getBoolean("is_enabled"));
    }
}
