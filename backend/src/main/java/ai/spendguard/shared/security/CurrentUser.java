package ai.spendguard.shared.security;

import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.util.UUID;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/** The authenticated user of the request, loaded fresh from user_account by the session guard (never from the session). */
public record CurrentUser(UUID id, String email, String displayName, boolean platformAdmin) {

    public static final String ATTRIBUTE = CurrentUser.class.getName();

    public static CurrentUser current() {
        CurrentUser u = currentOrNull();
        if (u == null) {
            throw new ApiException(ErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        return u;
    }

    /** Null when the request is anonymous (public endpoints). */
    public static CurrentUser currentOrNull() {
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        return ra != null && ra.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) instanceof CurrentUser cu ? cu : null;
    }
}
