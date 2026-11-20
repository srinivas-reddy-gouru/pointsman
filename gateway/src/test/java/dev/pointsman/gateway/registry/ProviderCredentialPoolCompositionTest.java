package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderCredential;
import dev.pointsman.gateway.registry.admin.RegistryProviderCredentialRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.registry.admin.TestIds;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Arc G phase 1: the registry composes a provider's outbound key POOL at load.
 *
 * <p>The primary member comes from {@code providers.credential_ref} and siblings from
 * {@code provider_credentials}. That asymmetry is deliberate and confined to this one composer:
 * the column is still what the admin door, the config-import round-trip and the seed file write,
 * so composing the primary here is what makes a provider with no sibling rows yield exactly the
 * pool it had before pools existed - identical BY CONSTRUCTION, with no backfill to drift and no
 * second copy of the same fact to go stale.
 */
class ProviderCredentialPoolCompositionTest {

    private static final UUID VENDOR_ID = UUID.randomUUID();

    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final RegistryProviderCredentialRepository credentials =
            mock(RegistryProviderCredentialRepository.class);

    private ModelRegistry registryWith(String primaryRef, List<RegistryProviderCredential> siblings) {
        RegistryProvider vendor = TestIds.provider(VENDOR_ID, "vendor", "openai_compatible");
        vendor.setCredentialRef(primaryRef);
        when(providerRepo.findAll()).thenReturn(List.of(vendor));
        // reload() falls back to the yaml seed on zero enabled rows, so the vendor needs a model
        // for its provider entry to reach the snapshot at all.
        when(models.findAllByEnabledTrue()).thenReturn(List.of(new RegistryModel(VENDOR_ID, "m1")));
        when(credentials.findAll()).thenReturn(siblings);
        ModelRegistry registry = new ModelRegistry(models, providerRepo, versions, seed(),
                new SimpleMeterRegistry());
        registry.setProviderCredentials(credentials);
        registry.reload();
        return registry;
    }

    private static RegistryProviderCredential sibling(String label, String ref, boolean enabled) {
        RegistryProviderCredential c =
                new RegistryProviderCredential(VENDOR_ID, label, ref, enabled);
        TestIds.setId(c, UUID.randomUUID());
        return c;
    }

    private RegistrySnapshot.ProviderEntry vendorIn(ModelRegistry registry) {
        return registry.snapshot().providers().get("vendor");
    }

    /**
     * M-POOL-OF-ONE-IS-TODAY (registry half). No sibling rows: the pool is exactly the credential
     * the provider always had, marked primary, carrying the provider's own id as its stable
     * identity because it has no row of its own to take one from.
     */
    @Test
    void M_POOL_OF_ONE_IS_TODAY_noSiblingRowsMeansTheCredentialItAlwaysHad() {
        RegistrySnapshot.ProviderEntry vendor = vendorIn(registryWith("env:HOME", List.of()));

        assertThat(vendor.credentialRef()).isEqualTo("env:HOME");
        assertThat(vendor.providerCredentials()).singleElement().satisfies(m -> {
            assertThat(m.isPrimary()).isTrue();
            assertThat(m.ref()).isEqualTo("env:HOME");
            assertThat(m.id()).isEqualTo(VENDOR_ID);
            assertThat(m.enabled()).isTrue();
            assertThat(m.present()).isTrue();
        });
    }

    /**
     * M-POOL-COMPOSES-PRIMARY-FIRST. Siblings join the primary, primary first, siblings in a
     * DETERMINISTIC order. Selection must not depend on how the database felt about returning
     * rows, or phase 3's round-robin tiebreak would silently vary between reloads.
     */
    @Test
    void M_POOL_COMPOSES_PRIMARY_FIRST_andSiblingsInAStableOrder() {
        RegistrySnapshot.ProviderEntry vendor = vendorIn(registryWith("env:HOME", List.of(
                sibling("zulu", "env:PATH", true),
                sibling("alpha", "env:PATH", true))));

        assertThat(vendor.providerCredentials()).hasSize(3);
        assertThat(vendor.providerCredentials().get(0).isPrimary()).isTrue();
        assertThat(vendor.providerCredentials().stream().map(RegistrySnapshot.ProviderCredential::label))
                .containsExactly("primary", "alpha", "zulu");
    }

    /**
     * M-POOL-CARRIES-DISABLED-BUT-NOT-AS-LIVE. A switched-off member stays VISIBLE in the pool so
     * an operator surface can say it exists and is off, and is excluded from the live set the
     * selector will read. Dropping it at load would make "disabled" and "deleted" the same fact.
     */
    @Test
    void M_POOL_CARRIES_DISABLED_BUT_NOT_AS_LIVE() {
        RegistrySnapshot.ProviderEntry vendor = vendorIn(registryWith("env:HOME", List.of(
                sibling("off", "env:PATH", false))));

        assertThat(vendor.providerCredentials()).hasSize(2);
        assertThat(vendor.livePoolMembers()).singleElement()
                .satisfies(m -> assertThat(m.isPrimary()).isTrue());
    }

    /**
     * M-POOL-MARKS-AN-UNRESOLVABLE-MEMBER-ABSENT. Presence is resolved per member at load, exactly
     * as it always was for the single credential: the snapshot records whether the env var
     * resolved and never the value.
     */
    @Test
    void M_POOL_MARKS_AN_UNRESOLVABLE_MEMBER_ABSENT() {
        RegistrySnapshot.ProviderEntry vendor = vendorIn(registryWith("env:HOME", List.of(
                sibling("missing", "env:POINTSMAN_DEFINITELY_NOT_SET_ANYWHERE", true))));

        assertThat(vendor.providerCredentials()).hasSize(2);
        assertThat(vendor.providerCredentials().get(1).present()).isFalse();
        assertThat(vendor.livePoolMembers()).singleElement()
                .satisfies(m -> assertThat(m.isPrimary()).isTrue());
        // The pool never holds a value, only the pointer.
        assertThat(vendor.providerCredentials()).allSatisfy(
                m -> assertThat(m.ref()).startsWith("env:"));
    }

    /**
     * M-CODE-BACKED-CONTRIBUTES-NO-PRIMARY. The three code-backed vendors keep their key in a
     * Spring AI property rather than a row, so there is no ref to compose a primary from and the
     * pool is honestly EMPTY rather than a member pointing at nothing. This is the second instance
     * of the filed finding that a code-backed provider cannot be quirked - same root, same fix
     * (migrating those three to registry rows), and out of scope for this arc.
     */
    @Test
    void M_CODE_BACKED_CONTRIBUTES_NO_PRIMARY() {
        RegistrySnapshot.ProviderEntry vendor = vendorIn(registryWith(null, List.of()));

        assertThat(vendor.providerCredentials()).isEmpty();
        assertThat(vendor.livePoolMembers()).isEmpty();
        assertThat(vendor.credentialRef()).isNull();
    }

    /**
     * M-POOL-ABSENT-REPOSITORY-IS-A-POOL-OF-ONE. Every fixture that predates provider pools wires
     * this registry without the sibling repository, and must compose exactly what it always did.
     * The optional collaborator is the reason phases 1 and 2 are a safe intermediate state.
     */
    @Test
    void M_POOL_ABSENT_REPOSITORY_IS_A_POOL_OF_ONE() {
        RegistryProvider vendor = TestIds.provider(VENDOR_ID, "vendor", "openai_compatible");
        vendor.setCredentialRef("env:HOME");
        when(providerRepo.findAll()).thenReturn(List.of(vendor));
        when(models.findAllByEnabledTrue()).thenReturn(List.of(new RegistryModel(VENDOR_ID, "m1")));
        ModelRegistry registry = new ModelRegistry(models, providerRepo, versions, seed(),
                new SimpleMeterRegistry());   // no setProviderCredentials
        registry.reload();

        assertThat(vendorIn(registry).providerCredentials()).singleElement()
                .satisfies(m -> assertThat(m.isPrimary()).isTrue());
    }

    /** An empty yaml seed: this class is about the provider POOL, not about catalog merging. */
    private static RegistrySeed seed() {
        return new RegistrySeed(
                new CatalogProperties(Map.of()),
                new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new RoutingProperties(List.of(), null, Map.of(), null, null, null, false, Map.of()),
                new ProviderProperties(null, null, null));
    }
}
