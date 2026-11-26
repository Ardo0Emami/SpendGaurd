package ai.spendguard.shared.db;

import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Transaction-owned {@code sp_getapplock} (04 section 1, 05 section 3.8, 06 section 11.6). Must be called inside a
 * transaction; the lock is released automatically at commit or rollback. Under READ_COMMITTED_SNAPSHOT a plain
 * transaction does not serialize "check then insert" sequences, this does.
 */
public final class Applock {

    private Applock() {}

    /**
     * @return {@code true} when granted (sp_getapplock return value &gt;= 0); {@code false} on timeout, deadlock victim or
     * error: callers must then write nothing and surface a retryable 503.
     */
    public static boolean tryExclusive(JdbcClient jdbc, String resource, int timeoutMillis) {
        Objects.requireNonNull(resource, "resource");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("sp_getapplock with @LockOwner='Transaction' requires an active transaction");
        }
        Integer rc = jdbc.sql("""
                        SET NOCOUNT ON;
                        -- mssql-jdbc uses IMPLICIT_TRANSACTIONS: a transaction only opens on the first table access, and EXEC
                        -- does not count, so without this sp_getapplock fails with -999 when it is the first statement.
                        IF @@TRANCOUNT = 0 BEGIN TRANSACTION;
                        DECLARE @rc INT;
                        EXEC @rc = sp_getapplock @Resource = :resource, @LockMode = 'Exclusive',
                                                 @LockOwner = 'Transaction', @LockTimeout = :timeout;
                        SELECT @rc;
                        """)
                .param("resource", resource)
                .param("timeout", timeoutMillis)
                .query(Integer.class)
                .single();
        return rc != null && rc >= 0;
    }
}
