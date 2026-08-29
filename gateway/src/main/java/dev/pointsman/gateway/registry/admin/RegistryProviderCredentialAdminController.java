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
 * {@code /admin/registry/providers/{providerId}/credentials} - a provider's SIBLING outbound keys
 * (Arc G phase 4). Nested under the provider because a key without one is meaningless, and beside
 * the provider door so that one registry control plane keeps one prefix and one security matcher.
 *
 * <p><b>Rotation is its own verb</b> ({@code POST /{id}/rotate}), not a field on the update. It
 * replaces the secret behind a LIVE key while keeping the key's identity, which is the only shape
 * that preserves the three things correlated on that id - the ledger's spend attribution, the
 * member cooldown, and the ChatModel cache entry - and it deserves its own line in the audit log
 * rather than being inferred from a changed field.
 *
 * <p><b>The read never exposes a secret.</b> Responses carry the {@code env:NAME} ref that is
 * already stored plus a per-instance {@code credential_resolves} boolean, exactly as the primary's
 * read does. There is no endpoint that resolves a ref, here or anywhere.
 *
 * <p>The per-method guard is load-bearing for the same P1a reason the provider door records: these
 * are GLOBAL configs that every org routes through, so an org-scoped TENANT_ADMIN or VIEWER must
 * never read or write them. Target platform root, floor ADMIN, one seam call per handler - the
 * shape {@code AuthzSeamRuleTest} enforces across every controller.
 */
@RestController
@RequestMapping("/admin/registry/providers/{providerId}/credentials")
public class RegistryProviderCredentialAdminController {

    /** The same gate as the provider door: one plane, one name in the shadow-authz evidence. */
    private static final String GATE = "registry.providers";

    private final RegistryProviderCredentialAdminService service;
    private final ControlPlaneAuthz authz;

    public RegistryProviderCredentialAdminController(RegistryProviderCredentialAdminService service,
                                                     ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping
    public List<RegistryProviderCredentialResponse> list(@PathVariable UUID providerId) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.list(providerId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RegistryProviderCredentialResponse create(
            @PathVariable UUID providerId,
            @RequestBody RegistryProviderCredentialRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.create(providerId, request);
    }

    /** Label, enabled and the TPM ceiling. The ref is refused here - it is a rotation. */
    @PutMapping("/{id}")
    public RegistryProviderCredentialResponse update(
            @PathVariable UUID providerId, @PathVariable UUID id,
            @RequestBody RegistryProviderCredentialRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.update(providerId, id, request);
    }

    /** Swap the secret behind this key, keeping its id. The old client drains; see the service. */
    @PostMapping("/{id}/rotate")
    public RegistryProviderCredentialResponse rotate(
            @PathVariable UUID providerId, @PathVariable UUID id,
            @RequestBody RotateProviderCredentialRequest request) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return service.rotate(providerId, id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID providerId, @PathVariable UUID id) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        service.delete(providerId, id);
    }
}
