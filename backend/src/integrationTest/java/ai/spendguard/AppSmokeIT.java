package ai.spendguard;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.support.SqlServerSupport;
import ai.spendguard.support.TestDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import ai.spendguard.support.TestMlPorts;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The whole application starts against the real database: restricted runtime login, Flyway as owner, Spring Session JDBC. */
@Import(TestMlPorts.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@ActiveProfiles("test")
class AppSmokeIT {

    static {
        TestDatabase.bootstrap("sg_app"); // database + logins only: the application runs Flyway itself
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String url = SqlServerSupport.jdbcUrl("sg_app");
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> "spendguard_app");
        r.add("spring.datasource.password", () -> TestDatabase.APP_PASSWORD);
        r.add("spring.flyway.url", () -> url);
        r.add("spring.flyway.user", () -> "spendguard_owner");
        r.add("spring.flyway.password", () -> TestDatabase.OWNER_PASSWORD);
    }

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @LocalManagementPort int managementPort;

    @Test
    void startsMigratesAndRunsOnRcsiWithTheRestrictedLogin() {
        assertThat(jdbc.queryForObject("SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = DB_NAME()", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT SUSER_NAME()", String.class)).isEqualTo("spendguard_app");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1", Integer.class)).isEqualTo(14);
    }

    @Test
    void actuatorHealthAndReadinessAreUpOnTheInternalPort() {
        ResponseEntity<String> health = rest.getForEntity("http://localhost:" + managementPort + "/actuator/health/readiness", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).contains("UP");
    }

    @Test
    void unauthenticatedBusinessRequestGetsProblemJsonWithCorrelationId() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-Correlation-Id", "smoke-corr-12345");
        ResponseEntity<String> res = rest.exchange("/api/v1/tenants/x/expenses", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(res.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(res.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("smoke-corr-12345");
        assertThat(res.getHeaders().getOrEmpty("Set-Cookie")).as("an API 401 creates no session").noneMatch(c -> c.startsWith("SESSION"));
        JsonNode body = new ObjectMapper().readTree(res.getBody());
        assertThat(body.get("code").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(body.get("correlationId").asText()).isEqualTo("smoke-corr-12345");
    }

    @Test
    void stateChangingRequestWithoutCsrfTokenIsRejected() throws Exception {
        ResponseEntity<String> res = rest.postForEntity("/api/v1/anything", new HttpEntity<>("{}", jsonHeaders()), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(new ObjectMapper().readTree(res.getBody()).get("code").asText()).isEqualTo("CSRF_TOKEN_INVALID");
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }
}
