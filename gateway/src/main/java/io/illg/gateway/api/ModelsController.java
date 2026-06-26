package io.illg.gateway.api;

import io.illg.gateway.api.dto.ModelInfo;
import io.illg.gateway.api.dto.ModelListResponse;
import io.illg.gateway.config.CatalogProperties.ModelMetadata;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.routing.ModelCatalog;
import io.illg.gateway.routing.RouterStrategy;
import io.illg.gateway.tenancy.PricingProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code GET /v1/models} — list all model IDs supported by this gateway instance.
 *
 * <p>Follows the OpenAI {@code /v1/models} wire format so any OpenAI-compatible client can discover
 * available models without modification. Gateway-specific extensions (tier, cost, modality, context
 * window) are included as additional fields when configured.
 *
 * <h2>What's included</h2>
 * <ol>
 *   <li><b>Concrete models</b> — real provider model IDs drawn from the operator's catalog, pricing
 *       table, and routing-group candidate lists.</li>
 *   <li><b>Model groups</b> — logical names (e.g. {@code chat-smart}) that route across multiple
 *       provider/model candidates; {@code object} is {@code "model-group"}.</li>
 *   <li><b>Deprecated aliases</b> — legacy IDs (e.g. {@code gpt-4}) that still work but resolve
 *       to a canonical model; {@code deprecated: true} and {@code alias_for} indicate the replacement.</li>
 * </ol>
 */
@RestController
@RequestMapping("/v1")
public class ModelsController {

    private final ModelCatalog catalog;
    private final RoutingProperties routing;
    private final ModelAliasProperties aliases;
    private final PricingProperties pricing;
    private final RouterStrategy router;

    public ModelsController(ModelCatalog catalog, RoutingProperties routing,
                            ModelAliasProperties aliases, PricingProperties pricing,
                            RouterStrategy router) {
        this.catalog = catalog;
        this.routing = routing;
        this.aliases = aliases;
        this.pricing = pricing;
        this.router = router;
    }

    // ── Endpoints ──────────────────────────────────────────────────────────────

    /** List all model IDs this gateway instance accepts, sorted alphabetically by ID. */
    @GetMapping("/models")
    public ModelListResponse listModels() {
        Map<String, List<String>> reverseAliases = buildReverseAliasMap();
        List<ModelInfo> result = new ArrayList<>();

        // 1. Concrete models (from catalog, pricing, alias targets, routing group candidates)
        catalog.concreteModelIds().forEach(id ->
                result.add(buildModelInfo(id, reverseAliases.getOrDefault(id, List.of()))));

        // 2. Routing group names (virtual IDs the caller can use as a model name)
        routing.groups().keySet().stream()
                .sorted()
                .forEach(groupName -> result.add(buildGroupInfo(groupName)));

        // 3. Deprecated aliases (still work, but callers should migrate to the canonical ID)
        aliases.aliases().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> result.add(buildAliasInfo(e.getKey(), e.getValue())));

        result.sort(Comparator.comparing(ModelInfo::id));
        return ModelListResponse.of(result);
    }

    /** Retrieve details for one model ID; 404 if this gateway does not know it. */
    @GetMapping("/models/{id}")
    public ModelInfo getModel(@PathVariable String id) {
        // Deprecated alias (check before isKnown — alias keys ARE in knownNames)
        String canonical = aliases.aliases().get(id);
        if (canonical != null) {
            return buildAliasInfo(id, canonical);
        }
        // Routing group
        if (routing.groups().containsKey(id)) {
            return buildGroupInfo(id);
        }
        // Concrete model
        if (catalog.isKnown(id)) {
            Map<String, List<String>> reverseAliases = buildReverseAliasMap();
            return buildModelInfo(id, reverseAliases.getOrDefault(id, List.of()));
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Model '" + id + "' is not supported by this gateway");
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private ModelInfo buildModelInfo(String id, List<String> deprecatedAliases) {
        ModelMetadata meta = catalog.catalogMetadata().get(id);
        PricingProperties.ModelRate rate = pricing.models().get(id);

        String provider = (meta != null && meta.provider() != null)
                ? meta.provider()
                : router.selectProvider(id);

        BigDecimal cost = null;
        if (rate != null && rate.inputPer1k() != null) {
            cost = rate.inputPer1k();
        } else if (meta != null) {
            cost = meta.costPer1k();
        }

        return new ModelInfo(
                id, "model", 0L, provider,
                meta != null ? meta.family() : null,
                meta != null ? meta.tier() : null,
                cost,
                meta != null && !meta.modality().isEmpty() ? meta.modality() : null,
                meta != null ? meta.context() : null,
                meta != null && !meta.params().isEmpty() ? meta.params() : null,
                meta != null && !meta.tags().isEmpty() ? meta.tags() : null,
                deprecatedAliases.isEmpty() ? null : new ArrayList<>(deprecatedAliases),
                null, null
        );
    }

    private ModelInfo buildGroupInfo(String groupName) {
        return new ModelInfo(
                groupName, "model-group", 0L, "illg-gateway",
                null, null, null, null, null, null, null, null, null, null);
    }

    private ModelInfo buildAliasInfo(String aliasKey, String canonical) {
        return new ModelInfo(
                aliasKey, "model", 0L, router.selectProvider(canonical),
                null, null, null, null, null, null, null, null,
                Boolean.TRUE, canonical);
    }

    private Map<String, List<String>> buildReverseAliasMap() {
        Map<String, List<String>> reverse = new HashMap<>();
        aliases.aliases().forEach((from, to) ->
                reverse.computeIfAbsent(to, k -> new ArrayList<>()).add(from));
        return reverse;
    }
}
