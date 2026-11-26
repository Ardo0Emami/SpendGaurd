package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.auth.PasswordHasher;
import ai.spendguard.identity.auth.PasswordPolicy;
import ai.spendguard.shared.config.SpendGuardProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** SEC-AUTH-10 and the policy part of SEC-AUTH-06: Argon2id format and parameters, rehash detection, NIST-style policy. */
class PasswordTest {

    private static PasswordHasher hasher(Map<String, String> o) {
        return new PasswordHasher(new Binder(new MapConfigurationPropertySource(o)).bindOrCreate("spendguard", SpendGuardProperties.class));
    }

    @Test
    void defaultsProduceArgon2idWithTheDesignedParameters() {
        PasswordHasher h = hasher(Map.of());
        String hash = h.encode("correct horse battery staple");
        assertThat(hash).startsWith("{argon2id}$argon2id$v=19$m=65536,t=3,p=1$");
        assertThat(h.matches("correct horse battery staple", hash)).isTrue();
        assertThat(h.matches("correct horse battery stapl3", hash)).isFalse();
        assertThat(h.matches("x", "not-a-hash")).isFalse();
        assertThat(h.needsUpgrade(hash)).isFalse();
    }

    @Test
    void changedParametersTriggerRehashOnNextLogin() {
        String old = hasher(Map.of("spendguard.security.argon2-memory-kib", "1024", "spendguard.security.argon2-iterations", "1"))
                .encode("correct horse battery staple");
        assertThat(hasher(Map.of()).needsUpgrade(old)).isTrue();
        assertThat(hasher(Map.of()).needsUpgrade("{bcrypt}$2a$10$abc")).isTrue();
    }

    @Test
    void policyAppliesLengthBlocklistAndContextWords() {
        assertThat(PasswordPolicy.check("short", "password", List.of())).extracting("code").contains("TOO_SHORT");
        assertThat(PasswordPolicy.check("a".repeat(129), "password", List.of())).extracting("code").contains("TOO_LONG");
        assertThat(PasswordPolicy.check("Password12345", "password", List.of())).extracting("code").contains("WEAK_PASSWORD");
        assertThat(PasswordPolicy.check("my-spendguard-secret", "password", List.of())).extracting("code").contains("WEAK_PASSWORD");
        assertThat(PasswordPolicy.check("jordan.lee-is-here-now", "password", List.of("jordan.lee"))).extracting("code").contains("WEAK_PASSWORD");
        assertThat(PasswordPolicy.check("plum-ladder-quartz-87", "password", List.of("jordan.lee"))).isEmpty(); // no composition rules
    }
}
