package ai.spendguard.identity.security;

import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.ProblemResponses;
import ai.spendguard.shared.web.Problems;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.util.StringUtils;

/**
 * Security posture of 05 sections 3-5: Spring Session cookie authentication, cookie-to-header CSRF, no CORS, JSON problem
 * responses, and the filter order SessionGuard -> CSRF -> authorization -> TenantAccessFilter / PlatformAdminFilter.
 */
@Configuration
public class SecurityConfig {

    @Bean
    CsrfTokenRepository csrfTokenRepository(@Value("${server.servlet.session.cookie.secure:false}") boolean secure) {
        CookieCsrfTokenRepository repo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repo.setCookieCustomizer(c -> c.sameSite("Strict").secure(secure).path("/"));
        return repo;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, CsrfTokenRepository csrfRepo, Problems problems, ObjectMapper mapper,
                                            UserRepository users, MembershipRepository memberships, Clock clock,
                                            SpendGuardProperties props) throws Exception {
        http
                .csrf(csrf -> csrf.csrfTokenRepository(csrfRepo).csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler()))
                .cors(AbstractHttpConfigurer::disable)
                // an API 401 must not create a session (SavedRequest) - only authentication does
                .requestCache(rc -> rc.requestCache(new org.springframework.security.web.savedrequest.NullRequestCache()))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(h -> h.frameOptions(f -> f.deny()).contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(EndpointRequest.toAnyEndpoint()).permitAll()
                        .requestMatchers("/api/v1/auth/csrf", "/api/v1/auth/bootstrap", "/api/v1/auth/login", "/api/v1/auth/logout",
                                "/api/v1/auth/invitations/redeem", "/api/v1/auth/credential-reset/redeem").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> ProblemResponses.write(res, mapper, problems.create(
                                SessionGuardFilter.expired(req) ? ErrorCode.SESSION_EXPIRED : ErrorCode.AUTHENTICATION_REQUIRED,
                                "Authentication is required.", req.getRequestURI())))
                        .accessDeniedHandler((req, res, ex) -> ProblemResponses.write(res, mapper, ex instanceof CsrfException
                                ? problems.create(ErrorCode.CSRF_TOKEN_INVALID, "Missing or invalid CSRF token.", req.getRequestURI())
                                : problems.create(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.",
                                        req.getRequestURI()))));
        http.addFilterAfter(new SessionGuardFilter(users, clock, props.session().absoluteTimeout()), SecurityContextHolderFilter.class);
        http.addFilterAfter(new TenantAccessFilter(memberships, problems, mapper), AuthorizationFilter.class);
        http.addFilterAfter(new PlatformAdminFilter(problems, mapper), TenantAccessFilter.class);
        return http.build();
    }

    /**
     * Cookie-to-header double submit for a SPA that echoes the raw cookie value: the header carries the raw token, the request
     * attribute stays BREACH-masked, and the cookie is rendered on every request so the SPA always has a token to echo.
     */
    static final class SpaCsrfTokenRequestHandler implements CsrfTokenRequestHandler {
        private final CsrfTokenRequestHandler plain = new CsrfTokenRequestAttributeHandler();
        private final CsrfTokenRequestHandler xor = new XorCsrfTokenRequestAttributeHandler();

        @Override
        public void handle(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
                           Supplier<CsrfToken> csrfToken) {
            xor.handle(request, response, csrfToken);
            csrfToken.get();
        }

        @Override
        public String resolveCsrfTokenValue(jakarta.servlet.http.HttpServletRequest request, CsrfToken csrfToken) {
            String header = request.getHeader(csrfToken.getHeaderName());
            return (StringUtils.hasText(header) ? plain : xor).resolveCsrfTokenValue(request, csrfToken);
        }
    }
}
