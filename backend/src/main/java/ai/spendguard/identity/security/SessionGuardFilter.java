package ai.spendguard.identity.security;

import ai.spendguard.identity.auth.SessionAuthenticator;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.shared.security.CurrentUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-request session checks that Spring Session does not do (05 section 5): the absolute 8 h lifetime from login, and a fresh
 * read of the account so a disabled user is cut off at once. The user (never roles or tenant) is exposed as a request attribute.
 * The idle timeout is Spring Session's sliding {@code maxInactiveInterval}.
 */
final class SessionGuardFilter extends OncePerRequestFilter {

    private static final String EXPIRED = SessionGuardFilter.class.getName() + ".expired";
    static final String SESSION_COOKIE = "SG_SESSION";

    private final UserRepository users;
    private final Clock clock;
    private final Duration absoluteTimeout;

    SessionGuardFilter(UserRepository users, Clock clock, Duration absoluteTimeout) {
        this.users = users;
        this.clock = clock;
        this.absoluteTimeout = absoluteTimeout;
    }

    /** True when the request presented a session that is no longer valid (idle or absolute expiry, logout, disabled account). */
    static boolean expired(HttpServletRequest req) {
        if (req.getAttribute(EXPIRED) != null) {
            return true;
        }
        if (req.getCookies() != null) {
            for (Cookie c : req.getCookies()) {
                if (SESSION_COOKIE.equals(c.getName()) && req.getAttribute(CurrentUser.ATTRIBUTE) == null) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            HttpSession session = req.getSession(false);
            Object loginAt = session == null ? null : session.getAttribute(SessionAuthenticator.LOGIN_AT);
            boolean tooOld = !(loginAt instanceof Long at) || clock.millis() - at > absoluteTimeout.toMillis();
            Optional<CurrentUser> user = tooOld ? Optional.empty() : users.findEnabled(UUID.fromString(auth.getName()));
            if (user.isPresent()) {
                req.setAttribute(CurrentUser.ATTRIBUTE, user.get());
            } else {
                SecurityContextHolder.clearContext();
                if (session != null) {
                    session.invalidate();
                }
                req.setAttribute(EXPIRED, Boolean.TRUE);
            }
        }
        chain.doFilter(req, res);
    }
}
