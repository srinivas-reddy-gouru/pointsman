package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.routing.ModelCatalog;
import dev.pointsman.gateway.routing.strategy.CostStrategy;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Test fixture: a {@link ModelRegistry} serving a yaml-SEEDED snapshot built from the given
 * properties — the exact cold-boot path production takes with no DB. Lets the old
 * properties-constructed unit tests keep their fixtures while the classes under test read the
 * snapshot, as they do in production.
 */
public final class TestRegistries {

    private TestRegistries() { }

    public static ModelRegistry seeded(CatalogProperties catalog, PricingProperties pricing,
                                       ModelAliasProperties aliases, RoutingProperties routing,
                                       ProviderProperties providers) {
        RegistryModelRepository models = mock(RegistryModelRepository.class);
        RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
        RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
        when(models.findAllByEnabledTrue()).thenThrow(new RuntimeException("test registry: no DB"));
        ModelRegistry registry = new ModelRegistry(models, providerRepo, versions,
                new RegistrySeed(
                        catalog != null ? catalog : new CatalogProperties(Map.of()),
                        pricing != null ? pricing : new PricingProperties(Map.of()),
                        aliases != null ? aliases : new ModelAliasProperties(Map.of()),
                        routing != null ? routing : emptyRouting(),
                        providers != null ? providers : new ProviderProperties(null, null, null)),
                new SimpleMeterRegistry());
        registry.initialLoad();
        return registry;
    }

    public static ModelRegistry ofAliases(ModelAliasProperties aliases) {
        return seeded(null, null, aliases, null, null);
    }

    public static ModelRegistry ofPricing(PricingProperties pricing) {
        return seeded(null, pricing, null, null, null);
    }

    public static ModelRegistry ofRouting(RoutingProperties routing) {
        return seeded(null, null, null, routing, null);
    }

    public static ModelRegistry ofProviders(ProviderProperties providers) {
        return seeded(null, null, null, null, providers);
    }

    // ── Construction bridges: the old properties-shaped fixtures, new snapshot-backed classes ──

    /** Same argument order the old 4-arg ModelCatalog constructor took. */
    public static ModelCatalog catalog(RoutingProperties routing, PricingProperties pricing,
                                       ModelAliasProperties aliases, CatalogProperties catalog) {
        return new ModelCatalog(seeded(catalog, pricing, aliases, routing, null), routing);
    }

    public static CostStrategy costStrategy(PricingProperties pricing) {
        return new CostStrategy(ofPricing(pricing),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private static RoutingProperties emptyRouting() {
        return new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of());
    }
}
