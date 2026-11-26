package ai.spendguard.identity.security;

import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.MembershipRepository.Access;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.ProblemResponses;
import ai.spendguard.shared.web.Problems;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Resolves the tenant of {@code /api/v1/tenants/{id}/...} on every request (05 section 5): one fresh read of membership + tenant
 * status + roles, no cache. Malformed id, unknown tenant, no membership, or a membership that is not ACTIVE all give the same
 * 404; a member of a SUSPENDED tenant gets 403 TENANT_SUSPENDED. Platform admins have no implicit tenant access.
 */
final class TenantAccessFilter extends OncePerRequestFilter {

    private static final Pattern TENANT_PATH = Pattern.compile("^/api/v1/tenants/([^/]+)(/.*)?$");

    private final MembershipRepository memberships;
    private final Problems problems;
    private final ObjectMapper mapper;

    TenantAccessFilter(MembershipRepository memberships, Problems problems, ObjectMapper mapper) {
        this.memberships = memberships;
        this.problems = problems;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        Matcher m = TENANT_PATH.matcher(req.getRequestURI());
        if (!m.matches()) {
            chain.doFilter(req, res);
            return;
        }
        Object user = req.getAttribute(CurrentUser.ATTRIBUTE);
        if (!(user instanceof CurrentUser cu)) {
            ProblemResponses.write(res, mapper, problems.create(ErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.", req.getRequestURI()));
            return;
        }
        UUID tenantId = parse(m.group(1));
        Optional<Access> access = tenantId == null ? Optional.empty() : memberships.loadAccess(cu.id(), tenantId);
        if (access.isEmpty()) {
            ProblemResponses.write(res, mapper, problems.create(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.", req.getRequestURI()));
            return;
        }
        if (!access.get().tenantActive()) {
            ProblemResponses.write(res, mapper, problems.create(ErrorCode.TENANT_SUSPENDED, "This tenant is suspended.", req.getRequestURI()));
            return;
        }
        req.setAttribute(TenantContext.ATTRIBUTE, access.get().context());
        chain.doFilter(req, res);
    }

    private static UUID parse(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
