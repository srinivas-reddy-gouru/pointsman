package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * {@code /admin/registry/providers} — a NEW PROVIDER IS AN API CALL, not a deploy (design §9).
 * Lives beside {@code /admin/registry/models}: one registry control plane, one prefix, one
 * security matcher.
 * ADMIN-gated like the rest of {@code /internal}. The typical onboarding flow:
 * create (disabled) → {@code POST /{id}/probe} → enable via PUT — see
 * {@code scripts/onboard-providers.sh} for the four launch vendors.
 *
 * <p>The per-method guard is load-bearing (P1a security finding): provider configs are
 * GLOBAL — every org routes through them — so an org-scoped TENANT_ADMIN or VIEWER must never
 * write here. CORE-4 group one converted the class-level {@code @PreAuthorize} into an
 * explicit seam call in every handler (target: platform root, floor ADMIN); still proven by
 * {@code RegistryProviderGuardTest} (mutation: drop a handler's seam call → the every-method
 * rule goes red, and dropping the check entirely → the guard test goes red).
 */
@RestController
@RequestMapping("/admin/registry/providers")
public class RegistryProviderAdminController {

    private static final String GATE = "registry.providers";

    private final RegistryProviderAdminService service;
    private final ControlPlaneAuthz authz;

    public RegistryProviderAdminController(RegistryProviderAdminService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/page")
    public RegistryPage<RegistryProviderResponse> page(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") int page,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "25") int size,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "") String search) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.page(page, size, search);
    }

    @GetMapping("/entry")
    public RegistryProviderResponse entry(@RequestParam String name) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.entry(name);
    }

    @GetMapping
    public List<RegistryProviderResponse> list() {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RegistryProviderResponse create(@RequestBody RegistryProviderRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.create(request);
    }

    @PutMapping("/{id}")
    public RegistryProviderResponse update(@PathVariable UUID id,
                                           @RequestBody RegistryProviderRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.update(id, request);
    }

    @org.springframework.web.bind.annotation.PatchMapping("/{id}")
    public RegistryProviderResponse edit(@PathVariable UUID id, @RequestBody RegistryProviderEdit request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.edit(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        service.delete(id);
    }

    /** 1-token health probe; {@code ?model=} overrides the probe model. Advisory — see service. */
    @PostMapping("/{id}/probe")
    public RegistryProviderResponse probe(@PathVariable UUID id,
                                          @RequestParam(value = "model", required = false) String model) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.probe(id, model);
    }
}
