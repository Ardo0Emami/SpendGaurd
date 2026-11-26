package ai.spendguard.shared.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** Fail-fast checks at startup: timeout ordering (03 section 16.1) and the production posture (12 section 3.1 ProdProfileGuard). */
@Component
public class StartupConfigValidator implements InitializingBean {

    private final SpendGuardProperties props;
    private final Environment env;

    public StartupConfigValidator(SpendGuardProperties props, Environment env) {
        this.props = props;
        this.env = env;
    }

    @Override
    public void afterPropertiesSet() {
        props.validateTimeouts();
        if (env.acceptsProfiles(Profiles.of("prod"))) {
            if ("fake".equals(props.llm().provider())) {
                throw new IllegalStateException("prod profile: spendguard.llm.provider=fake is not allowed");
            }
            if (!env.getProperty("server.servlet.session.cookie.secure", Boolean.class, false)) {
                throw new IllegalStateException("prod profile: session cookie must be Secure");
            }
            if (env.getProperty("spendguard.demo-reset-enabled", Boolean.class, false)) {
                throw new IllegalStateException("prod profile: demo reset must be disabled");
            }
        }
    }
}
