package ai.spendguard.identity.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Component;

/**
 * Establishes and tears down the Spring Session JDBC session (05 sections 3.4, 3.5). The session carries only the user id
 * (principal name) and the login time; roles and tenant are always loaded fresh. A new login always creates a new session
 * (fixation), and the CSRF token is rotated on login and logout.
 */
@Component
public class SessionAuthenticator {

    public static final String LOGIN_AT = "sg.loginAt";

    private final HttpSessionSecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();
    private final CsrfTokenRepository csrf;
    private final SessionService sessions;
    private final Clock clock;

    public SessionAuthenticator(CsrfTokenRepository csrf, SessionService sessions, Clock clock) {
        this.csrf = csrf;
        this.sessions = sessions;
        this.clock = clock;
    }

    /** New authenticated session; any previous session of this browser is destroyed first, nothing carries over. */
    public void startSession(HttpServletRequest req, HttpServletResponse res, UUID userId) {
        HttpSession old = req.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        sessions.evictOldest(userId);
        HttpSession session = req.getSession(true);
        Authentication auth = UsernamePasswordAuthenticationToken.authenticated(userId.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(auth);
        SecurityContextHolder.setContext(ctx);
        contextRepository.saveContext(ctx, req, res);
        session.setAttribute(LOGIN_AT, clock.millis());
        rotateCsrf(req, res);
    }

    /** Same session content, new session id (EXISTING_ACCOUNT redemption, password change). */
    public void rotateSessionId(HttpServletRequest req, HttpServletResponse res) {
        if (req.getSession(false) != null) {
            req.changeSessionId();
        }
        rotateCsrf(req, res);
    }

    public void endSession(HttpServletRequest req, HttpServletResponse res) {
        HttpSession s = req.getSession(false);
        if (s != null) {
            s.invalidate();
        }
        SecurityContextHolder.clearContext();
        rotateCsrf(req, res);
    }

    private void rotateCsrf(HttpServletRequest req, HttpServletResponse res) {
        csrf.saveToken(csrf.generateToken(req), req, res);
    }
}
