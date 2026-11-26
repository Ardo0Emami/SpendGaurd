package ai.spendguard.identity.auth;

import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Argon2id password hashing (05 section 3.2): {@code {argon2id}} prefix through a DelegatingPasswordEncoder so parameters can be
 * upgraded, a semaphore bounding concurrent hash computations (excess waits briefly, then 503), NFKC-normalized input, and a
 * dummy hash so unknown users cost the same as known ones.
 */
@Component
public class PasswordHasher {

    private static final Pattern PARAMS = Pattern.compile("m=(\\d+),t=(\\d+),p=(\\d+)");

    private final PasswordEncoder encoder;
    private final Semaphore permits;
    private final long waitMillis;
    private final int memoryKib;
    private final int iterations;
    private final int parallelism;
    private final String dummyHash;

    public PasswordHasher(SpendGuardProperties props) {
        SpendGuardProperties.Security s = props.security();
        this.memoryKib = s.argon2MemoryKib();
        this.iterations = s.argon2Iterations();
        this.parallelism = s.argon2Parallelism();
        Argon2PasswordEncoder argon = new Argon2PasswordEncoder(16, 32, parallelism, memoryKib, iterations);
        this.encoder = new DelegatingPasswordEncoder("argon2id", Map.of("argon2id", argon));
        this.permits = new Semaphore(s.maxConcurrentHashes(), true);
        this.waitMillis = s.hashWait().toMillis();
        this.dummyHash = encoder.encode(randomSecret());
    }

    public String encode(String raw) {
        return guarded(() -> encoder.encode(normalize(raw)));
    }

    /** False for a wrong password and for a stored value that is not a recognised hash. */
    public boolean matches(String raw, String hash) {
        return guarded(() -> {
            try {
                return encoder.matches(normalize(raw), hash);
            } catch (IllegalArgumentException e) {
                return false;
            }
        });
    }

    /** Same cost as a real verification; the result is always false. Used when no account (or no usable invitation) exists. */
    public void burn(String raw) {
        matches(raw, dummyHash);
    }

    /** True when the stored hash was made with parameters other than the configured ones (rehash on next successful login). */
    public boolean needsUpgrade(String hash) {
        if (hash == null) {
            return true;
        }
        Matcher m = PARAMS.matcher(hash);
        return !hash.startsWith("{argon2id}") || !m.find() || Integer.parseInt(m.group(1)) != memoryKib
                || Integer.parseInt(m.group(2)) != iterations || Integer.parseInt(m.group(3)) != parallelism;
    }

    /** A hash nobody knows the password of (accounts created before their credential-setup token is redeemed). */
    public String unusableHash() {
        return encode(randomSecret());
    }

    private <T> T guarded(java.util.function.Supplier<T> work) {
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS);
            if (!acquired) {
                throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.").retryAfter(2);
            }
            return work.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.").retryAfter(2);
        } finally {
            if (acquired) {
                permits.release();
            }
        }
    }

    static String normalize(String raw) {
        return Normalizer.normalize(raw, Normalizer.Form.NFKC);
    }

    private static String randomSecret() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }
}
