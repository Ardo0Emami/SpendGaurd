package ai.spendguard.modelregistry.internal;

import ai.spendguard.modelregistry.ModelRegistryService;
import ai.spendguard.modelregistry.ModelRegistryService.RegisterModelCommand;
import ai.spendguard.modelregistry.ModelVersionView;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Model registry endpoints (10 section 3.2 platform, 3.10 tenant read). Activate/retire ignore expectedVersion: the table has no row version. */
@RestController
@RequestMapping("/api/v1")
class ModelRegistryController {

    record RegisterRequest(String version, String sha256, BigDecimal threshold, String featureSchemaVersion, String artifactUri,
                           JsonNode metadata) {}

    private final ModelRegistryService models;
    private final Authorizer authz;
    private final ObjectMapper mapper;

    ModelRegistryController(ModelRegistryService models, Authorizer authz, ObjectMapper mapper) {
        this.models = models;
        this.authz = authz;
        this.mapper = mapper;
    }

    @GetMapping("/platform/models")
    List<Map<String, Object>> list(HttpServletRequest req, @RequestParam(required = false) String status) {
        Params.allowOnly(req, "status");
        authz.requirePlatform(Permission.MODEL_VIEW);
        return models.list(status).stream().map(m -> view(m, true)).toList();
    }

    @GetMapping("/platform/models/{id}")
    Map<String, Object> get(@PathVariable String id) {
        authz.requirePlatform(Permission.MODEL_VIEW);
        return view(models.byId(uuid(id)).orElseThrow(ModelRegistryController::notFound), true);
    }

    @PostMapping("/platform/models")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> register(@RequestBody RegisterRequest b) {
        CurrentUser u = authz.requirePlatform(Permission.MODEL_REGISTRY_MANAGE);
        return view(models.register(u.id(), new RegisterModelCommand(b.version(), b.sha256(), b.threshold(), b.featureSchemaVersion(),
                b.artifactUri(), b.metadata())), true);
    }

    @PostMapping("/platform/models/{id}/activate")
    Map<String, Object> activate(@PathVariable String id) {
        CurrentUser u = authz.requirePlatform(Permission.MODEL_REGISTRY_MANAGE);
        return view(models.activate(u.id(), uuid(id)), true);
    }

    @PostMapping("/platform/models/{id}/retire")
    Map<String, Object> retire(@PathVariable String id) {
        CurrentUser u = authz.requirePlatform(Permission.MODEL_REGISTRY_MANAGE);
        return view(models.retire(u.id(), uuid(id)), true);
    }

    /** Tenant users see the active model and the registered/retired history, without artifact paths. */
    @GetMapping("/tenants/{tenantId}/models")
    List<Map<String, Object>> tenantList(@PathVariable String tenantId) {
        authz.require(Permission.MODEL_VIEW);
        return models.list(null).stream().map(m -> view(m, false)).toList();
    }

    private Map<String, Object> view(ModelVersionView m, boolean platform) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", m.id());
        o.put("version", m.version());
        o.put("sha256", m.sha256());
        o.put("threshold", m.threshold());
        o.put("featureSchemaVersion", m.featureSchemaVersion());
        o.put("status", m.status());
        o.put("createdAt", Wire.ts(m.registeredAt()));
        o.put("activatedAt", Wire.ts(m.activatedAt()));
        if (platform) {
            o.put("artifactUri", m.artifactUri());
            try {
                o.put("metadata", mapper.readTree(m.metadataJson()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        return o;
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The model was not found.");
    }
}
