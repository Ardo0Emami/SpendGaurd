package ai.spendguard.shared.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

/**
 * Foundation security posture (05 sections 3-4): session cookie + double-submit CSRF, JSON problem responses for 401/403,
 * no CORS. Authentication, TenantAccessFilter and RBAC are added by the identity module in later phases; until then every
 * business path requires authentication and only the (internal-port) actuator endpoints are open.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, Problems problems, ObjectMapper mapper) throws Exception {
        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(new XorCsrfTokenRequestAttributeHandler()))
                .cors(AbstractHttpConfigurer::disable)
                // an API 401 must not create a session (SavedRequest) - only authentication does
                .requestCache(rc -> rc.requestCache(new org.springframework.security.web.savedrequest.NullRequestCache()))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(h -> h.frameOptions(f -> f.deny()).contentTypeOptions(Customizer.withDefaults()))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(EndpointRequest.toAnyEndpoint()).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> write(res, mapper,
                                problems.create(ErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.", req.getRequestURI())))
                        .accessDeniedHandler((req, res, ex) -> write(res, mapper, ex instanceof CsrfException
                                ? problems.create(ErrorCode.CSRF_TOKEN_INVALID, "Missing or invalid CSRF token.", req.getRequestURI())
                                : problems.create(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.", req.getRequestURI()))));
        return http.build();
    }

    private static void write(HttpServletResponse res, ObjectMapper mapper, ProblemDetail pd) throws java.io.IOException {
        res.setStatus(pd.getStatus());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(res.getOutputStream(), pd);
    }
}
