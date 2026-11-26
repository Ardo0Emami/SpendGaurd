package ai.spendguard.identity.auth;

import ai.spendguard.identity.member.InvitationService;
import ai.spendguard.identity.persistence.UserRepository;
import ai.spendguard.identity.persistence.UserRepository.UserRow;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public and session endpoints of 10 section 3.1. */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    record LoginRequest(@NotBlank @Size(max = 320) String email, @NotBlank @Size(max = 4096) String password) {}

    record BootstrapRequest(@NotBlank @Size(max = 512) String token, @NotBlank @Size(max = 200) String displayName,
                            @NotBlank @Size(max = 4096) String password) {}

    record RedeemRequest(@NotBlank String mode, @NotBlank @Size(max = 512) String token, @Size(max = 4096) String password,
                         @Size(max = 200) String displayName, Boolean consent) {}

    record CredentialResetRequest(@NotBlank @Size(max = 512) String token, @NotBlank @Size(max = 4096) String newPassword) {}

    private final AuthService auth;
    private final SessionAuthenticator sessions;
    private final MeService me;
    private final InvitationService invitations;
    private final UserRepository users;
    private final LoginThrottle throttle;

    AuthController(AuthService auth, SessionAuthenticator sessions, MeService me, InvitationService invitations, UserRepository users,
                   LoginThrottle throttle) {
        this.auth = auth;
        this.sessions = sessions;
        this.me = me;
        this.invitations = invitations;
        this.users = users;
        this.throttle = throttle;
    }

    /** The XSRF-TOKEN cookie is rendered by the CSRF filter on every request; this endpoint only gives the SPA a safe GET to prime it. */
    @GetMapping("/csrf")
    ResponseEntity<Void> csrf() {
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/login")
    MeResponse login(@Valid @RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
        UserRow user = auth.login(body.email(), body.password(), req.getRemoteAddr());
        sessions.startSession(req, res, user.id());
        return me.me(user.id(), user.email(), user.displayName(), user.platformAdmin());
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest req, HttpServletResponse res) {
        CurrentUser u = CurrentUser.currentOrNull();
        if (u != null) {
            auth.auditLogout(u.id());
        }
        sessions.endSession(req, res); // idempotent: no session is fine
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/bootstrap")
    ResponseEntity<Map<String, Object>> bootstrap(@Valid @RequestBody BootstrapRequest body) {
        UserRow u = auth.bootstrap(body.token(), body.displayName().trim(), body.password());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", u.id(), "email", u.email(), "displayName", u.displayName(),
                "isPlatformAdmin", u.platformAdmin()));
    }

    @PostMapping("/invitations/redeem")
    ResponseEntity<MeResponse> redeem(@Valid @RequestBody RedeemRequest body, HttpServletRequest req, HttpServletResponse res) {
        boolean existing = "EXISTING_ACCOUNT".equals(body.mode());
        if (!existing && !"NEW_ACCOUNT".equals(body.mode())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("mode", "INVALID_ENUM", "mode must be NEW_ACCOUNT or EXISTING_ACCOUNT.")), Map.of());
        }
        CurrentUser session = CurrentUser.currentOrNull();
        if (existing && session == null) {
            // evaluated before the token is looked at, so it depends on no invitation data (05 section 3.7.1)
            throw new ApiException(ErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (!existing && (body.password() == null || body.password().isEmpty())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("password", "REQUIRED", "Password is required.")), Map.of());
        }
        InvitationService.Redeemed r = invitations.redeem(!existing, body.token(), body.password(), body.displayName(), body.consent(),
                session == null ? null : session.id(), req.getRemoteAddr());
        if (existing) {
            sessions.rotateSessionId(req, res); // same account, new session id
        } else {
            sessions.startSession(req, res, r.userId());
        }
        Optional<UserRow> user = users.findById(r.userId());
        MeResponse out = me.me(r.userId(), user.get().email(), user.get().displayName(), user.get().platformAdmin());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy", "no-referrer").body(out);
    }

    @PostMapping("/credential-reset/redeem")
    ResponseEntity<Void> credentialReset(@Valid @RequestBody CredentialResetRequest body, HttpServletRequest req) {
        String ip = req.getRemoteAddr();
        throttle.checkIp(ip).ifPresent(t -> {
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, "Too many attempts; try again later.").retryAfter(t.retryAfterSeconds());
        });
        try {
            auth.redeemCredentialToken(body.token(), body.newPassword());
        } catch (ApiException e) {
            if (e.code() == ErrorCode.INVALID_TOKEN) {
                throttle.recordFailure(LoginThrottle.ANONYMOUS, ip);
            }
            throw e;
        }
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }
}
