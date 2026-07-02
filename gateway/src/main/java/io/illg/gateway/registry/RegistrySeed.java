package io.illg.gateway.registry;

import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.tenancy.PricingProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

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
        // Union of everything the yaml knows a price or metadata for.
        Set<String> ids = new LinkedHashSet<>();
        ids.addAll(catalog.models().keySet());
        ids.addAll(pricing.models().keySet());

        Map<String, RegistrySnapshot.ModelEntry> models = new HashMap<>();
        for (String id : ids) {
            CatalogProperties.ModelMetadata meta = catalog.models().get(id);
            PricingProperties.ModelRate rate = pricing.models().get(id);
            String provider = meta != null && meta.provider() != null ? meta.provider() : inferProvider(id);
            models.put(id, new RegistrySnapshot.ModelEntry(
                    provider,
                    id,
                    rate != null ? rate.inputPer1k() : null,
                    rate != null ? rate.outputPer1k() : null,
                    meta != null ? meta.context() : null,
                    null,                                   // max_output has no yaml source
                    Map.of(),
                    null,                                   // per-model fallback has no yaml source
                    null,
                    meta != null ? meta.tags() : List.of()));
        }

        List<RegistrySnapshot.RoutingPattern> patterns = new ArrayList<>();
        for (RoutingProperties.RoutingRule rule : routing.rules()) {
            for (String p : rule.patterns()) {
                patterns.add(new RegistrySnapshot.RoutingPattern(Pattern.compile(p), rule.provider(), null));
            }
        }

        Map<String, String> providerFallbacks = new HashMap<>();
        putIfPresent(providerFallbacks, "openai", providers.openaiFallbackModel());
        putIfPresent(providerFallbacks, "anthropic", providers.anthropicFallbackModel());
        putIfPresent(providerFallbacks, "ollama", providers.ollamaFallbackModel());

        return new RegistrySnapshot(RegistrySnapshot.SEED_VERSION, models, aliases.aliases(),
                patterns, providerFallbacks);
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
