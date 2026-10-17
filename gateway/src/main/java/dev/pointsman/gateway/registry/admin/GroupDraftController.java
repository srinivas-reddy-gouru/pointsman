package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Read-only draft checks. Does not apply configuration, evaluate conditions, or call a provider. */
@RestController
@RequestMapping("/admin/registry/group-drafts")
public class GroupDraftController {
    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final RoutingProperties routing;
    private final ModelRegistry registry;
    private final ControlPlaneAuthz authz;

    public GroupDraftController(RegistryModelRepository models, RegistryProviderRepository providers,
                                RoutingProperties routing, ModelRegistry registry, ControlPlaneAuthz authz) {
        this.models = models; this.providers = providers; this.routing = routing; this.registry = registry; this.authz = authz;
    }

    public record Member(UUID modelId, String weight) { }
    public record Draft(String name, String strategy, String objective, String when, String downgradeTo,
                        List<Member> candidates) { }
    public record Reference(UUID id, @com.fasterxml.jackson.annotation.JsonProperty("provider_name") String providerName,
                            @com.fasterxml.jackson.annotation.JsonProperty("model_id") String modelId, boolean enabled) { }
    public record Validation(List<String> errors, List<Reference> models) { }

    @PostMapping("/references")
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<Reference> references(@RequestBody List<UUID> ids) {
        authorize();
        return resolve(ids);
    }

    @PostMapping("/validate")
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Validation validate(@RequestBody Draft d) {
        authorize();
        if (d.candidates() == null || d.candidates().size() > 1000) {
            throw AdminException.badRequest("A draft supports at most 1000 members");
        }
        var errors = new ArrayList<String>();
        if (d.name() == null || !d.name().matches("[A-Za-z][A-Za-z0-9_-]{0,63}")) errors.add("Invalid group name");
        var snapshot = registry.snapshot();
        if (routing.groups().containsKey(Objects.toString(d.name(), "")) || snapshot.models().containsKey(Objects.toString(d.name(), ""))
                || snapshot.aliases().containsKey(Objects.toString(d.name(), "")) || models.existsByModelId(Objects.toString(d.name(), ""))) errors.add("This name already belongs to a group or model");
        if (!dev.pointsman.gateway.routing.strategy.RoutingStrategies.isKnown(d.strategy())) errors.add("Unknown strategy");
        if (d.objective() != null && (!"bandit".equals(d.strategy())
                || !RoutingProperties.ModelGroup.OBJECTIVES.contains(d.objective()))) errors.add("Invalid objective");
        if (d.when() != null && !d.when().isBlank()) {
            try { new org.springframework.expression.spel.standard.SpelExpressionParser().parseExpression(d.when()); }
            catch (org.springframework.expression.ParseException ex) { errors.add("Invalid condition syntax"); }
        }
        if (d.downgradeTo() != null && !d.downgradeTo().isBlank()
                && (d.downgradeTo().equals(d.name()) || !routing.groups().containsKey(d.downgradeTo()))) {
            errors.add("Choose an existing, different fallback group");
        }
        if (d.candidates().isEmpty()) errors.add("Select at least one enabled model");
        var ids = d.candidates().stream().map(m -> m == null ? null : m.modelId()).toList();
        var refs = resolve(ids);
        var enabled = refs.stream().filter(Reference::enabled).map(Reference::id).collect(java.util.stream.Collectors.toSet());
        if (new HashSet<>(ids).size() != ids.size()) errors.add("Each model can appear only once");
        long total = 0;
        for (var m : d.candidates()) {
            if (m == null || !enabled.contains(m.modelId())) errors.add("A selected provider/model is missing or disabled");
            try {
                if (m == null || m.weight() == null || !m.weight().matches("[0-9]{1,10}")) throw new NumberFormatException();
                long weight = Long.parseLong(m.weight());
                if (weight < 1 || weight > Integer.MAX_VALUE) throw new NumberFormatException();
                total += weight;
            } catch (NumberFormatException ex) { errors.add("Weights must be positive gateway integers"); }
        }
        if (total > Integer.MAX_VALUE) errors.add("The total weight exceeds the gateway integer range");
        return new Validation(errors.stream().distinct().toList(), refs);
    }

    private void authorize() {
        authz.requireAtLeast("registry.models", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
    }
    private List<Reference> resolve(List<UUID> ids) {
        if (ids == null || ids.size() > 1000 || ids.stream().anyMatch(Objects::isNull)) throw AdminException.badRequest("Provide at most 1000 non-null registration IDs");
        if (ids.isEmpty()) return List.of();
        var rows = models.findAllById(new LinkedHashSet<>(ids));
        var ps = new HashMap<UUID, RegistryProvider>();
        providers.findAllById(rows.stream().map(RegistryModel::getProviderId).distinct().toList()).forEach(p -> ps.put(p.getId(), p));
        return rows.stream().map(m -> {
            var p = ps.get(m.getProviderId());
            return new Reference(m.getId(), p == null ? "unknown" : p.getName(), m.getModelId(), m.isEnabled() && p != null && p.isEnabled());
        }).sorted(Comparator.comparing(r -> r.id().toString())).toList();
    }
}
