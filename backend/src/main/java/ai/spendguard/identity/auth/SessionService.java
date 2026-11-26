package ai.spendguard.identity.auth;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Server-side session revocation on the Spring Session JDBC tables (05 sections 3.5 and 3.7.5). The principal name of every
 * session is the user id, so a user's sessions can be found without loading them.
 */
@Component
public class SessionService {

    static final int MAX_SESSIONS_PER_USER = 5;

    private final JdbcClient jdbc;

    public SessionService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Credential reset, account disabling: every session of the user (attribute rows cascade). */
    public int deleteAll(UUID userId) {
        return jdbc.sql("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = :u").param("u", userId.toString()).update();
    }

    /** Password change: every session except the current one. */
    public int deleteOthers(UUID userId, String currentSessionId) {
        return jdbc.sql("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = :u AND SESSION_ID <> :s")
                .param("u", userId.toString()).param("s", currentSessionId).update();
    }

    /** Concurrent sessions are allowed up to 5 per user; called before the new session is persisted, so 4 existing ones are kept. */
    public void evictOldest(UUID userId) {
        jdbc.sql("""
                        DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = :u AND PRIMARY_ID NOT IN
                            (SELECT TOP (:max) PRIMARY_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME = :u ORDER BY CREATION_TIME DESC)""")
                .param("u", userId.toString()).param("max", MAX_SESSIONS_PER_USER - 1).update();
    }
}
