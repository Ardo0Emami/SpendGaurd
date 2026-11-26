package ai.spendguard.identity.auth;

import ai.spendguard.identity.persistence.MembershipRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Assembles {@code GET /me}: the user and the ACTIVE memberships with tenant status, time zone, currency and fresh roles. */
@Service
public class MeService {

    private final MembershipRepository memberships;

    public MeService(MembershipRepository memberships) {
        this.memberships = memberships;
    }

    public MeResponse me(UUID id, String email, String displayName, boolean platformAdmin) {
        var list = memberships.activeMembershipsOf(id).stream().map(m -> new MeResponse.Membership(m.tenantId(), m.slug(), m.displayName(),
                m.tenantStatus(), m.membershipId(), m.roles().stream().sorted().toList(), m.timeZone(), m.defaultCurrency(),
                new MeResponse.Tenant(m.tenantId(), m.slug(), m.displayName(), m.tenantStatus(), m.timeZone(), m.defaultCurrency()))).toList();
        return new MeResponse(new MeResponse.User(id, email, displayName, platformAdmin), list);
    }
}
