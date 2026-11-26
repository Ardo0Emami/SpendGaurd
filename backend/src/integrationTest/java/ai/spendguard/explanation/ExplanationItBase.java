package ai.spendguard.explanation;

import ai.spendguard.explanation.provider.FakeExplanationProvider;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@Import(MlAssessmentTestConfig.class)
abstract class ExplanationItBase extends ApiIntegrationTest {

    @Autowired protected FakeExplanationProvider fake;

    protected ExplanationSeed seed;
    protected TenantFx tenant;
    protected UserFx owner;
    protected UserFx reviewer;
    protected UserFx auditor;
    protected UserFx admin;
    protected ApiClient reviewerClient;

    @BeforeEach
    void setUpTenant() {
        fake.reset();
        seed = new ExplanationSeed(jdbc);
        tenant = fx.tenant();
        owner = fx.member(tenant, AppRole.EMPLOYEE);
        reviewer = fx.member(tenant, AppRole.REVIEWER);
        auditor = fx.member(tenant, AppRole.AUDITOR);
        admin = fx.member(tenant, AppRole.TENANT_ADMIN);
        reviewerClient = fx.login(reviewer);
    }

    protected String explanations(UUID expenseId, int rev) {
        return fx.path(tenant, "/expenses/" + expenseId + "/revisions/" + rev + "/explanations");
    }

    protected String summaryPath(UUID expenseId, int rev) {
        return fx.path(tenant, "/expenses/" + expenseId + "/revisions/" + rev + "/evidence-summary");
    }

    protected int count(String sql, Object... params) {
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            s = s.param("p" + i, params[i]);
        }
        return s.query(Integer.class).single();
    }

    protected int rows(UUID expenseId) {
        return count("SELECT COUNT(*) FROM explanation WHERE expense_id = :p0", expenseId);
    }
}
