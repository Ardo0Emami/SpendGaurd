package ai.spendguard.support;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.PasswordHasher;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for API-level integration tests: the whole application on a random port against the real SQL Server database
 * {@code sg_api} (runtime login {@code spendguard_app}, Flyway as owner, RCSI asserted before every test). All subclasses share
 * one Spring context. Every test creates its own tenants and users through {@link #fx}, so tests never depend on each other.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@ActiveProfiles("test")
@Import({TestMlPorts.class, TestFaults.class})
public abstract class ApiIntegrationTest {

    public static final String DATABASE = "sg_api";

    static {
        TestDatabase.bootstrap(DATABASE); // database + logins only: the application runs Flyway itself
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String url = SqlServerSupport.jdbcUrl(DATABASE);
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> "spendguard_app");
        r.add("spring.datasource.password", () -> TestDatabase.APP_PASSWORD);
        r.add("spring.flyway.url", () -> url);
        r.add("spring.flyway.user", () -> "spendguard_owner");
        r.add("spring.flyway.password", () -> TestDatabase.OWNER_PASSWORD);
    }

    @LocalServerPort protected int port;
    @Autowired protected JdbcClient jdbc;
    @Autowired protected PasswordHasher hasher;

    protected TestFixtures fx;

    @BeforeEach
    void initFixtures() {
        fx = new TestFixtures(jdbc, hasher, "http://localhost:" + port);
        assertThat(jdbc.sql("SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = DB_NAME()").query(Integer.class).single())
                .as("RCSI must be ON").isEqualTo(1);
    }

    protected ApiClient anonymous() {
        return fx.anonymous();
    }
}
