package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;

/** Scalar inventory counts for setup/canvas: no full model or provider list. */
@RestController
@RequestMapping("/admin/registry/summary")
public class RegistrySummaryController {
    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final ControlPlaneAuthz authz;
    private final dev.pointsman.gateway.registry.ModelRegistry registry;
    public RegistrySummaryController(RegistryModelRepository models, RegistryProviderRepository providers, ControlPlaneAuthz authz, dev.pointsman.gateway.registry.ModelRegistry registry) {
        this.registry=registry; this.models=models; this.providers=providers; this.authz=authz;
    }
    public record Summary(long providers, long enabledProviders, long models, long enabledModels, long runtimeModels, long runtimeTools, long missingCredentials, long registryVersion) { }
    @GetMapping
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Summary summary() {
        authz.requireAtLeast("registry.models", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var snapshot = registry.snapshot();
        long tools = snapshot.models().values().stream().filter(m -> m.capabilityVector() != null
                && m.capabilityVector().features().contains(dev.pointsman.gateway.registry.CapabilityVector.Feature.TOOLS)).count();
        long missing = snapshot.providers().values().stream().filter(p -> p.enabled() && !p.credentialPresent()).count();
        return new Summary(providers.count(), providers.countByEnabledTrue(), models.count(), models.countEnabledPairs(), snapshot.models().size(), tools, missing, snapshot.version());
    }
}
