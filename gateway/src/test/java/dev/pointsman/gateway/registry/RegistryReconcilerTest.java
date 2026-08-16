package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.TestIds;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The missed-message backstop: pub/sub is fire-and-forget and the snapshot has no TTL, so an
 * instance whose listener was detached during a publish (Redis restart) must still converge —
 * within one reconcile interval, via the version-compare poll. Deterministic: {@code reconcile()}
 * is driven directly; the interval wiring itself is pinned by the annotation assertion.
 */
class RegistryReconcilerTest {

    private static final java.util.UUID OPENAI_ID = java.util.UUID.randomUUID();

    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private ModelRegistry registry;
    private RegistryReconciler reconciler;

    @BeforeEach
    void wire() {
        when(providerRepo.findAll()).thenReturn(List.of(
                TestIds.provider(OPENAI_ID, "openai", "openai")));
        registry = new ModelRegistry(models, providerRepo, versions, seed(), new SimpleMeterRegistry());
        reconciler = new RegistryReconciler(registry, versions);
    }

    @Test
    void anInstanceThatMissedThePublishConvergesOnTheNextPoll() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(row("gpt-r", "0.000150")));
        when(versions.currentVersion()).thenReturn(Optional.of(1L));
        registry.initialLoad();
        assertThat(registry.snapshot().version()).isEqualTo(1L);

        // The DB moves to version 2 — but no registry.changed message ever arrives (detached listener).
        when(models.findAllByEnabledTrue()).thenReturn(List.of(row("gpt-r", "0.000999")));
        when(versions.currentVersion()).thenReturn(Optional.of(2L));

        reconciler.reconcile();   // the poll notices 2 != 1 and reloads

        assertThat(registry.snapshot().version()).isEqualTo(2L);
        assertThat(registry.snapshot().entry("gpt-r").inputPer1k()).isEqualByComparingTo("0.000999");
    }

    @Test
    void aConvergedInstancePollsOnlyTheSingleVersionRow() {
        when(models.findAllByEnabledTrue()).thenReturn(List.of(row("gpt-r", "0.000150")));
        when(versions.currentVersion()).thenReturn(Optional.of(1L));
        registry.initialLoad();

        reconciler.reconcile();
        reconciler.reconcile();

        // Converged polls cost one single-row SELECT each — the full read ran only at boot.
        verify(models, times(1)).findAllByEnabledTrue();
    }

    @Test
    void servingTheSeedWithTheDbStillDownStaysQuietAndStaysOnTheSeed() {
        when(models.findAllByEnabledTrue()).thenThrow(new RuntimeException("db down"));
        when(versions.currentVersion()).thenThrow(new RuntimeException("db down"));
        registry.initialLoad();
        assertThat(registry.snapshot().isSeed()).isTrue();

        reconciler.reconcile();   // version probe fails → skip; no reload-failure noise every minute

        assertThat(registry.snapshot().isSeed()).isTrue();
        verify(models, times(1)).findAllByEnabledTrue();   // only the boot attempt — no reload storm
    }

    @Test
    void theDbComingBackHealsSeedToTruthThroughThePoll() {
        when(models.findAllByEnabledTrue()).thenThrow(new RuntimeException("db down"));
        registry.initialLoad();
        assertThat(registry.snapshot().isSeed()).isTrue();

        org.mockito.Mockito.reset(models, versions);       // the DB comes back
        when(models.findAllByEnabledTrue()).thenReturn(List.of(row("gpt-r", "0.000150")));
        when(versions.currentVersion()).thenReturn(Optional.of(3L));

        reconciler.reconcile();   // the poll IS the heal path

        assertThat(registry.snapshot().isSeed()).isFalse();
        assertThat(registry.snapshot().version()).isEqualTo(3L);
    }

    @Test
    void thePollIsWiredToTheConfigurableInterval() throws Exception {
        Scheduled scheduled = RegistryReconciler.class.getMethod("reconcile")
                .getAnnotation(Scheduled.class);
        assertThat(scheduled).isNotNull();
        assertThat(scheduled.fixedDelayString()).contains("pointsman.registry.reconcile-interval-ms")
                                                .contains("60000");
    }

    private static RegistryModel row(String id, String price) {
        RegistryModel row = new RegistryModel(OPENAI_ID, id);
        row.setInputPer1k(new BigDecimal(price));
        row.setOutputPer1k(new BigDecimal("0.000600"));
        row.setEnabled(true);
        return row;
    }

    private static RegistrySeed seed() {
        return new RegistrySeed(new CatalogProperties(Map.of()), new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of()),
                new ProviderProperties(null, null, null));
    }
}
