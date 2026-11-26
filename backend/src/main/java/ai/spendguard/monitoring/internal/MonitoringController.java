package ai.spendguard.monitoring.internal;

import ai.spendguard.modelregistry.ModelVersionView;
import ai.spendguard.monitoring.internal.MonitoringService.Window;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.CursorCodec;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Monitoring endpoints (10 section 3.10) and the platform ops overview (3.2). Tenant data is scoped by the path tenant. */
@RestController
@RequestMapping("/api/v1")
class MonitoringController {

    private final MonitoringService monitoring;
    private final Authorizer authz;
    private final CursorCodec cursors;
    private final Clock clock;

    MonitoringController(MonitoringService monitoring, Authorizer authz, CursorCodec cursors, Clock clock) {
        this.monitoring = monitoring;
        this.authz = authz;
        this.cursors = cursors;
        this.clock = clock;
    }

    @GetMapping("/tenants/{tenantId}/monitoring/summary")
    ObjectNode summary(HttpServletRequest req, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                       @RequestParam(required = false) String modelVersion, @RequestParam(required = false) String bucket,
                       @RequestParam(required = false) String feedbackAsOf) {
        Params.allowOnly(req, "from", "to", "modelVersion", "bucket", "feedbackAsOf");
        TenantContext ctx = authz.require(Permission.MONITORING_VIEW);
        Window w = monitoring.window(from, to);
        LocalDateTime asOf = feedbackAsOf == null ? Wire.utc(clock) : monitoring.instant(feedbackAsOf, "feedbackAsOf");
        return monitoring.summary(ctx.tenantId(), w, monitoring.resolveModel(modelVersion), asOf);
    }

    @GetMapping("/tenants/{tenantId}/monitoring/drift")
    ObjectNode drift(HttpServletRequest req, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                     @RequestParam(required = false) String modelVersion) {
        Params.allowOnly(req, "from", "to", "modelVersion");
        TenantContext ctx = authz.require(Permission.MONITORING_VIEW);
        return monitoring.driftReport(ctx.tenantId(), monitoring.window(from, to), monitoring.resolveModel(modelVersion));
    }

    @GetMapping("/tenants/{tenantId}/monitoring/inference-attempts")
    ObjectNode attempts(HttpServletRequest req, @RequestParam(required = false) String status, @RequestParam(required = false) String modelVersion,
                        @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                        @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        Params.allowOnly(req, "status", "modelVersion", "from", "to", "cursor", "limit");
        TenantContext ctx = authz.require(Permission.MONITORING_VIEW);
        ModelVersionView model = modelVersion == null ? null : monitoring.resolveModel(modelVersion);
        ObjectNode page = monitoring.attempts(ctx.tenantId(), monitoring.window(from, to), status, model, cursors.decode(cursor), Params.limit(limit, 50));
        page.put("nextCursor", page.get("more").asBoolean() ? cursors.encode(page.get("lastSeq").asLong()) : null);
        page.remove("more");
        page.remove("lastSeq");
        return page;
    }

    @GetMapping("/platform/ops/overview")
    ObjectNode ops(HttpServletRequest req, @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        Params.allowOnly(req, "from", "to");
        authz.requirePlatform(Permission.PLATFORM_OPS_VIEW);
        return monitoring.opsOverview(monitoring.window(from, to));
    }
}
