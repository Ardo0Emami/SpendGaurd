package ai.spendguard.identity.auth;

import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.time.Wire;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Login throttling (05 section 3.6) on the {@code login_attempt} table. Per normalized email: after 5 consecutive failures in the
 * window the account identity is locked 1 minute, after 10 five minutes, after 15 fifteen minutes (progressive, capped, never
 * permanent). Per IP: 20 failures in the window block the IP for the window. Counters apply to nonexistent emails identically.
 * A success resets the email counter. Throttled requests are not counted again, so a lock cannot be extended by hammering.
 * shortcut: rows are never purged; add a scheduled delete of rows older than a day when the table grows.
 */
@Component
public class LoginThrottle {

    public record Throttled(int retryAfterSeconds, boolean newlyLocked) {}

    private final JdbcClient jdbc;
    private final Clock clock;
    private final int maxFailures;
    private final int ipMaxFailures;
    private final Duration window;

    public LoginThrottle(JdbcClient jdbc, Clock clock, SpendGuardProperties props) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.maxFailures = props.security().loginMaxFailures();
        this.ipMaxFailures = props.security().ipMaxFailures();
        this.window = props.security().loginLockWindow();
    }

    /** Empty when the attempt may proceed. */
    public Optional<Throttled> check(String emailHash, String ip) {
        LocalDateTime now = Wire.utc(clock);
        LocalDateTime since = now.minus(window);
        Optional<Throttled> email = emailLock(emailHash, since, now);
        Optional<Throttled> byIp = ipLock(ip, since, now);
        if (email.isPresent() && byIp.isPresent()) {
            return email.get().retryAfterSeconds() >= byIp.get().retryAfterSeconds() ? email : byIp;
        }
        return email.isPresent() ? email : byIp;
    }

    /** Key used for failures that belong to no email (invitation / credential token redemption): only the IP limit applies. */
    public static final String ANONYMOUS = "0".repeat(64);

    /** IP-only check for the public token-redemption endpoints (05 section 3.7.2: per-IP limits apply to redemption). */
    public Optional<Throttled> checkIp(String ip) {
        LocalDateTime now = Wire.utc(clock);
        return ipLock(ip, now.minus(window), now);
    }

    public void recordFailure(String emailHash, String ip) {
        record(emailHash, ip, false);
    }

    public void recordSuccess(String emailHash, String ip) {
        record(emailHash, ip, true);
    }

    /** True when the failure just recorded moved the email into a lock tier (the "lock event" that is audited). */
    public boolean justLocked(String emailHash) {
        LocalDateTime now = Wire.utc(clock);
        return failuresSinceSuccess(emailHash, now.minus(window)) % maxFailures == 0
                && failuresSinceSuccess(emailHash, now.minus(window)) > 0;
    }

    private Optional<Throttled> emailLock(String emailHash, LocalDateTime since, LocalDateTime now) {
        int n = failuresSinceSuccess(emailHash, since);
        if (n < maxFailures) {
            return Optional.empty();
        }
        LocalDateTime last = jdbc.sql("SELECT MAX(attempted_at) FROM login_attempt WHERE email_hash = :h AND succeeded = 0")
                .param("h", emailHash).query(LocalDateTime.class).single();
        Duration lock = n >= maxFailures * 3 ? Duration.ofMinutes(15) : n >= maxFailures * 2 ? Duration.ofMinutes(5) : Duration.ofMinutes(1);
        return remaining(last.plus(lock), now);
    }

    private Optional<Throttled> ipLock(String ip, LocalDateTime since, LocalDateTime now) {
        Integer n = jdbc.sql("SELECT COUNT(*) FROM login_attempt WHERE ip = :ip AND succeeded = 0 AND attempted_at > :since")
                .param("ip", ip).param("since", since).query(Integer.class).single();
        if (n < ipMaxFailures) {
            return Optional.empty();
        }
        LocalDateTime last = jdbc.sql("SELECT MAX(attempted_at) FROM login_attempt WHERE ip = :ip AND succeeded = 0")
                .param("ip", ip).query(LocalDateTime.class).single();
        return remaining(last.plus(window), now);
    }

    private static Optional<Throttled> remaining(LocalDateTime until, LocalDateTime now) {
        long secs = Duration.between(now, until).toSeconds() + 1;
        return secs > 0 && until.isAfter(now) ? Optional.of(new Throttled((int) secs, false)) : Optional.empty();
    }

    private int failuresSinceSuccess(String emailHash, LocalDateTime since) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM login_attempt
                        WHERE email_hash = :h AND succeeded = 0 AND attempted_at > :since
                          AND attempted_at > ISNULL((SELECT MAX(attempted_at) FROM login_attempt WHERE email_hash = :h AND succeeded = 1),
                                                    CAST('0001-01-01' AS DATETIME2(3)))""")
                .param("h", emailHash).param("since", since).query(Integer.class).single();
    }

    private void record(String emailHash, String ip, boolean succeeded) {
        jdbc.sql("INSERT INTO login_attempt (email_hash, ip, succeeded, attempted_at) VALUES (:h, :ip, :ok, :now)")
                .param("h", emailHash).param("ip", ip.length() > 64 ? ip.substring(0, 64) : ip).param("ok", succeeded)
                .param("now", Wire.utc(clock)).update();
    }
}
