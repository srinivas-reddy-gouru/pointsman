package io.illg.gateway.registry.admin;

import io.illg.gateway.registry.RegistryChangePublisher;
import io.illg.gateway.tenancy.AdminAuditor;
import io.illg.gateway.tenancy.AdminException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The control plane's write-time fail-fast — the validation that replaces the boot-time crash yaml
 * config used to give. One test per rejection; each proves the invalid row never reaches the
 * repository (so it can never reach a snapshot), plus the happy-path pipeline ordering:
 * write → version bump (same tx) → audit → publish.
 */
class RegistryAdminServiceTest {

    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final AdminAuditor auditor = mock(AdminAuditor.class);
    private final RegistryChangePublisher publisher = mock(RegistryChangePublisher.class);

    private final RegistryAdminService service = new RegistryAdminService(
            models, versions, auditor, Optional.of(publisher),
            Set.of("openai", "anthropic", "ollama"), true /* budget enforcement on */);

    // ── The six rejections ─────────────────────────────────────────────────────

    @Test
    void rejectsAMalformedModelId() {
        assertThatThrownBy(() -> service.create(req(b -> b.modelId = "has spaces!")))
                .isInstanceOf(AdminException.class).hasMessageContaining("malformed model_id");
        verify(models, never()).save(any());
    }

    @Test
    void rejectsAnUnknownProviderName() {
        assertThatThrownBy(() -> service.create(req(b -> b.provider = "grok")))
                .isInstanceOf(AdminException.class).hasMessageContaining("unknown provider_name")
                .hasMessageContaining("Phase 2");   // dynamic providers are explicitly later
        verify(models, never()).save(any());
    }

    @Test
    void rejectsANonCompilingRoutingPattern() {
        assertThatThrownBy(() -> service.create(req(b -> b.patterns = List.of("(["))))
                .isInstanceOf(AdminException.class).hasMessageContaining("does not compile");
        verify(models, never()).save(any());
    }

    @Test
    void rejectsAFallbackModelThatResolvesToNothing() {
        when(models.findAll()).thenReturn(List.of());   // no other rows exist

        assertThatThrownBy(() -> service.create(req(b -> b.fallback = "ghost-model")))
                .isInstanceOf(AdminException.class).hasMessageContaining("resolves to nothing");
        verify(models, never()).save(any());
    }

    @Test
    void rejectsADuplicateAlias() {
        RegistryModel other = new RegistryModel("openai", "gpt-existing");
        other.setAliases(List.of("fast-model"));
        when(models.findAll()).thenReturn(List.of(other));

        assertThatThrownBy(() -> service.create(req(b -> b.aliases = List.of("fast-model"))))
                .isInstanceOf(AdminException.class).hasMessageContaining("already mapped");
        verify(models, never()).save(any());
    }

    @Test
    void rejectsEnabledTrueWithNullPricingWhileBudgetEnforcementIsOn() {
        // The LiteLLM staleness failure, made structurally impossible: null means "nobody set it".
        assertThatThrownBy(() -> service.create(req(b -> { b.input = null; b.output = null; })))
                .isInstanceOf(AdminException.class).hasMessageContaining("null pricing");
        verify(models, never()).save(any());

        // An EXPLICIT zero is a deliberate statement (local/free models) and is allowed.
        when(models.findAll()).thenReturn(List.of());
        service.create(req(b -> { b.input = BigDecimal.ZERO; b.output = BigDecimal.ZERO; }));
        verify(models).save(any());
    }

    // ── The pipeline ordering ──────────────────────────────────────────────────

    @Test
    void aMutationWritesBumpsAuditsThenPublishes() {
        when(models.findAll()).thenReturn(List.of());
        when(versions.currentVersion()).thenReturn(Optional.of(7L));

        service.create(req(b -> { }));

        var order = inOrder(models, versions, auditor, publisher);
        order.verify(models).save(any(RegistryModel.class));
        order.verify(versions).bump();                       // same tx as the write
        order.verify(auditor).record(eq("registry.model.create"), eq("registry_model"), any(), any());
        order.verify(publisher).publishChanged(7L);          // defers to after-commit internally

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(anyString(), anyString(), any(), detail.capture());
        assertThat(detail.getValue()).containsEntry("model_id", "gpt-new")
                                     .containsEntry("registry_version", 7L);
    }

    // ── Fixture ────────────────────────────────────────────────────────────────

    private static final class B {
        String provider = "openai";
        String modelId = "gpt-new";
        List<String> aliases = null;
        BigDecimal input = new BigDecimal("0.000150");
        BigDecimal output = new BigDecimal("0.000600");
        String fallback = null;
        List<String> patterns = null;
    }

    private static RegistryModelRequest req(java.util.function.Consumer<B> customize) {
        B b = new B();
        customize.accept(b);
        return new RegistryModelRequest(b.provider, b.modelId, b.aliases, b.input, b.output,
                128_000, null, Map.of(), b.fallback, b.patterns, true, null, null);
    }
}
