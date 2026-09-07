package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.tenancy.PricingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the cold-boot fallback snapshot from the yaml {@code *Properties} beans — used ONLY when
 * the registry's first DB load fails (database unreachable) or the {@code models} table has no
 * enabled rows. The yaml classes are demoted to exactly this seed role once the registry is live:
 * the gateway always serves <em>something</em>, and the first successful reload with rows heals to
 * DB truth.
 *
 * <p>Seed snapshots carry {@link RegistrySnapshot#SEED_VERSION} so dashboards (and the healing
 * logic) can tell "serving yaml" from any DB-backed version.
 */
@Component
public class RegistrySeed {

    private static final Logger log = LoggerFactory.getLogger(RegistrySeed.class);

    private final CatalogProperties catalog;
    private final PricingProperties pricing;
    private final ModelAliasProperties aliases;
    private final RoutingProperties routing;
    private final ProviderProperties providers;

    public RegistrySeed(CatalogProperties catalog, PricingProperties pricing,
                        ModelAliasProperties aliases, RoutingProperties routing,
                        ProviderProperties providers) {
        this.catalog = catalog;
        this.pricing = pricing;
        this.aliases = aliases;
        this.routing = routing;
        this.providers = providers;
    }

    public RegistrySnapshot build() {
        // Union of everything the yaml declares SERVICEABLE: catalog + pricing + the provider
        // fallback models + every routing-group candidate. Spine ① made this completeness
        // load-bearing: A* under an all-INHERIT chain is exactly this model set, and a fallback
        // hop to a model absent from it is (correctly) filtered out of the chain — so a
        // yaml-routable model missing here would silently lose its availability role (found by
        // UpstreamAuthContractTest when llama3.2, the ollama substitute, vanished from the chain).
        Set<String> ids = new LinkedHashSet<>();
        ids.addAll(catalog.models().keySet());
        ids.addAll(pricing.models().keySet());
        ids.addAll(providerFallbacks().values());
        for (RoutingProperties.ModelGroup group : routing.groups().values()) {
            for (RoutingProperties.Candidate candidate : group.candidates()) {
                if (candidate.model() != null && !candidate.model().isBlank()) {
                    ids.add(candidate.model());
                }
            }
        }

        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        for (String id : ids) {
            CatalogProperties.ModelMetadata meta = catalog.models().get(id);
            PricingProperties.ModelRate rate = pricing.models().get(id);
            String provider = meta != null && meta.provider() != null ? meta.provider() : inferProvider(id);
            // The seed is the one door the admin validation never sees: params: [embeddings, tools]
            // would otherwise load carrying both claims. The operator wrote this file and can fix
            // it, so a half-declared row REFUSES THE BOOT naming the model and both sides -
            // honest where a silent load would not be. A stored row gets the reader's strip
            // instead (ModelRegistry), because refusing there would take a running gateway down.
            java.util.List<String> conflicts = CapabilityVector.parse(capabilitiesOf(meta),
                    meta != null ? meta.context() : null, null).embeddingsConflicts();
            if (!conflicts.isEmpty()) {
                throw new IllegalStateException("routing.yml catalog model '" + id + "' declares "
                        + "embeddings beside " + conflicts + " - a vector model serves no chat request, "
                        + "so a chat claim beside it is a half-declared row; drop one side "
                        + "(params: [embeddings] alone, text modality only)");
            }
            models.put(id, new RegistrySnapshot.ModelEntry(
                    provider,
                    id,
                    rate != null ? rate.inputPer1k() : null,
                    rate != null ? rate.outputPer1k() : null,
                    meta != null ? meta.context() : null,
                    null,                                   // max_output has no yaml source
                    capabilitiesOf(meta),                   // family/tier/modality/params ride capabilities
                    null,                                   // per-model fallback has no yaml source
                    null,
                    meta != null ? meta.tags() : List.of()));
        }

        // routing.yml's rules block is RETIRED: nothing has consumed per-model/per-provider
        // patterns since the routing-single-path hardening (requests resolve through Gate-1 to a
        // registry id; concreteRoute reads the row's provider). The binding stays so existing
        // files boot, but silence would be the lying-controls shape - so a non-empty block gets
        // ONE honest warning instead of quiet acceptance.
        if (routing.rules() != null && !routing.rules().isEmpty()) {
            log.warn("routing.yml carries {} routing rule(s) with patterns - RETIRED and ignored: "
                    + "requests resolve through the registry, not name patterns. Remove the rules "
                    + "block; model-to-provider mapping lives on the registry rows.",
                    routing.rules().size());
        }

        Map<String, String> providerFallbacks = new HashMap<>();
        putIfPresent(providerFallbacks, "openai", providers.openaiFallbackModel());
        putIfPresent(providerFallbacks, "anthropic", providers.anthropicFallbackModel());
        putIfPresent(providerFallbacks, "ollama", providers.ollamaFallbackModel());

        return new RegistrySnapshot(RegistrySnapshot.SEED_VERSION, models, aliases.aliases(),
                providerFallbacks, seedProviders());
    }

    /**
     * Catalog metadata that has no dedicated V6 column (family/tier/modality/params + the yaml's
     * blended cost) rides the {@code capabilities} map — the same place a DB row would carry it.
     */
    /** Package-private alias so {@code SeedCapabilityDeclarationTest} can pin THE SEED'S OWN
     *  writer against the parser, rather than a hand-built copy of it that could drift. */
    static Map<String, Object> capabilitiesOfForTest(CatalogProperties.ModelMetadata meta) {
        return capabilitiesOf(meta);
    }

    private static Map<String, Object> capabilitiesOf(CatalogProperties.ModelMetadata meta) {
        if (meta == null) {
            return Map.of();
        }
        Map<String, Object> caps = new HashMap<>();
        if (meta.family() != null)               caps.put("family", meta.family());
        if (meta.tier() != null)                 caps.put("tier", meta.tier());
        if (meta.costPer1k() != null)            caps.put("cost_per_1k", meta.costPer1k().toPlainString());
        if (!meta.modality().isEmpty())          caps.put("modality", meta.modality());
        if (!meta.params().isEmpty())            caps.put("params", meta.params());
        return caps;
    }

    /** Whether the yaml carries model config a live DB registry supersedes (the one-time WARN). */
    boolean hasYamlModelConfig() {
        return !catalog.models().isEmpty() || !pricing.models().isEmpty() || !aliases.aliases().isEmpty();
    }

    /** The seed's provider entries: the three code adapters, enabled, config owned by their beans. */
    static Map<String, RegistrySnapshot.ProviderEntry> seedProviders() {
        Map<String, RegistrySnapshot.ProviderEntry> providers = new HashMap<>();
        for (String name : new String[] {"openai", "anthropic", "ollama"}) {
            providers.put(name, new RegistrySnapshot.ProviderEntry(
                    name, name, null, Map.of(), Map.of(), null, true, null, true));
        }
        return providers;
    }

    /** The provider fallback map is yaml-sourced in BOTH snapshot build paths this phase. */
    Map<String, String> providerFallbacks() {
        Map<String, String> fallbacks = new HashMap<>();
        putIfPresent(fallbacks, "openai", providers.openaiFallbackModel());
        putIfPresent(fallbacks, "anthropic", providers.anthropicFallbackModel());
        putIfPresent(fallbacks, "ollama", providers.ollamaFallbackModel());
        return fallbacks;
    }

    private static void putIfPresent(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    /** The Week-0 prefix convention, for pricing-only models the catalog carries no provider for. */
    private String inferProvider(String modelId) {
        String m = modelId.toLowerCase();
        if (m.startsWith("gpt")) return "openai";
        if (m.startsWith("claude")) return "anthropic";
        if (m.startsWith("llama") || m.startsWith("mistral") || m.startsWith("phi")) return "ollama";
        return routing.defaultProvider() != null ? routing.defaultProvider() : "openai";
    }
}
