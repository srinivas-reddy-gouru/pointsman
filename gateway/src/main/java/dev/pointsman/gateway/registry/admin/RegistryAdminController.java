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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The registry's control-plane REST surface — ADMIN-scoped like the identity admin CRUD. A model
 * or a price change is one call here: validated, written with a same-tx version bump, audited, and
 * propagated to every instance after commit. The data plane never reads these endpoints or the
 * tables behind them (the plane-separation invariant, pinned by the architecture test).
 *
 * <p>CORE-4 group one: operator-only, converted onto the authorization seam. Every handler
 * states its own check (target: the platform root, floor ADMIN, forbidden refusal); the old
 * {@code hasRole('ADMIN')} evaluation is passed through as the boolean the seam compares
 * against, so with the flag off behaviour is unchanged.
 */
@RestController
@RequestMapping("/admin/registry/models")
public class RegistryAdminController {

    private static final String GATE = "registry.models";

    private final RegistryAdminService service;
    private final ControlPlaneAuthz authz;

    public RegistryAdminController(RegistryAdminService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/page")
    public RegistryPage<RegistryModelResponse> page(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") int page,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "25") int size,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "") String search,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean enabledOnly) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.page(page, size, search, enabledOnly);
    }

    /** Read-only exact-ID validation for drafts; no registry mutation. */
    @PostMapping("/availability")
    public List<String> availableIds(@RequestBody List<String> ids) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.availableIds(ids);
    }

    @GetMapping
    public List<RegistryModelResponse> list() {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RegistryModelResponse create(@RequestBody RegistryModelRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.create(request);
    }

    @PutMapping("/{id}")
    public RegistryModelResponse update(@PathVariable UUID id, @RequestBody RegistryModelRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.update(id, request);
    }

    @org.springframework.web.bind.annotation.PatchMapping("/{id}")
    public RegistryModelResponse edit(@PathVariable UUID id, @RequestBody RegistryModelEdit request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.edit(id, request);
    }

    @GetMapping("/{id}")
    public RegistryModelResponse entry(@PathVariable UUID id) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.entry(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        service.delete(id);
    }
}
