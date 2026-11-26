package ai.spendguard.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A database created exactly like production: the real {@code deploy/db/bootstrap.sql} (RCSI ON, three logins) run as sa,
 * then the real Flyway migrations run as {@code spendguard_owner}. Tests use the restricted {@code spendguard_app} login.
 */
public final class TestDatabase {

    public static final String OWNER_PASSWORD = "Owner_Test_Pw_1!";
    public static final String APP_PASSWORD = "App_Test_Pw_1!";
    public static final String RO_PASSWORD = "Ro_Test_Pw_1!";

    private static final Map<String, TestDatabase> CACHE = new ConcurrentHashMap<>();

    public final String name;
    public final HikariDataSource app;
    public final JdbcClient jdbc;
    public final TransactionTemplate tx;

    private TestDatabase(String name) {
        this.name = name;
        this.app = pool(name, "spendguard_app", APP_PASSWORD, 40);
        this.jdbc = JdbcClient.create(app);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(app));
    }

    /** Creates (once per JVM and name) the database, runs bootstrap + all migrations. */
    public static TestDatabase migrated(String name) {
        return CACHE.computeIfAbsent(name, n -> {
            bootstrap(n);
            Flyway.configure()
                    .dataSource(SqlServerSupport.jdbcUrl(n), "spendguard_owner", OWNER_PASSWORD)
                    .locations("classpath:db/migration")
                    .validateOnMigrate(true).cleanDisabled(true)
                    .load().migrate();
            return new TestDatabase(n);
        });
    }

    /** Bootstrap only (no migrations): for MigrationIT, which drives Flyway itself. */
    public static void bootstrap(String database) {
        String script = readBootstrapScript()
                .replace("$(DB_NAME)", database)
                .replace("$(OWNER_PASSWORD)", OWNER_PASSWORD)
                .replace("$(APP_PASSWORD)", APP_PASSWORD)
                .replace("$(RO_PASSWORD)", RO_PASSWORD);
        try (Connection c = java.sql.DriverManager.getConnection(SqlServerSupport.jdbcUrl("master"), "sa", SqlServerSupport.saPassword());
             Statement st = c.createStatement()) {
            for (String batch : script.split("(?im)^\\s*GO\\s*$")) {
                if (!batch.isBlank()) {
                    st.execute(batch);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("bootstrap.sql failed", e);
        }
    }

    public static HikariDataSource pool(String database, String user, String password, int size) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SqlServerSupport.jdbcUrl(database));
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(size);
        cfg.setMinimumIdle(0);
        cfg.setAutoCommit(true);
        return new HikariDataSource(cfg);
    }

    public static DataSource ownerPool(String database) {
        return pool(database, "spendguard_owner", OWNER_PASSWORD, 4);
    }

    /** Every concurrency suite starts here: the design assumes RCSI is ON (12 section 5.2a). */
    public void assertRcsiOn() {
        Integer on = jdbc.sql("SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = DB_NAME()")
                .query(Integer.class).single();
        assertThat(on).as("sys.databases.is_read_committed_snapshot_on").isEqualTo(1);
    }

    /** Runs the supplier in one transaction (commit on return, rollback on exception). */
    public <T> T inTx(java.util.function.Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    public int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private static String readBootstrapScript() {
        Path root = Path.of(System.getProperty("spendguard.repo-root", ".."));
        try {
            return Files.readString(root.resolve("deploy/db/bootstrap.sql"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read deploy/db/bootstrap.sql from " + root.toAbsolutePath(), e);
        }
    }

}
