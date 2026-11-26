package ai.spendguard.identity.security;

import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.ProblemResponses;
import ai.spendguard.shared.web.Problems;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/** {@code /api/v1/platform/**} requires {@code is_platform_admin}, read fresh from user_account for this request (05 section 5, item 5). */
final class PlatformAdminFilter extends OncePerRequestFilter {

    private final Problems problems;
    private final ObjectMapper mapper;

    PlatformAdminFilter(Problems problems, ObjectMapper mapper) {
        this.problems = problems;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        if (req.getRequestURI().startsWith("/api/v1/platform/") || req.getRequestURI().equals("/api/v1/platform")) {
            Object user = req.getAttribute(CurrentUser.ATTRIBUTE);
            if (!(user instanceof CurrentUser cu) || !cu.platformAdmin()) {
                ProblemResponses.write(res, mapper, problems.create(ErrorCode.ACCESS_DENIED,
                        "You do not have permission to perform this action.", req.getRequestURI()));
                return;
            }
        }
        chain.doFilter(req, res);
    }
}
