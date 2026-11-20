package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
    private static final java.util.UUID OPENAI_ID = java.util.UUID.randomUUID();

    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final AdminAuditor auditor = mock(AdminAuditor.class);
    private final RegistryChangePublisher publisher = mock(RegistryChangePublisher.class);

    private final RegistryAdminService service = new RegistryAdminService(
            models, providerRepo, versions, auditor, Optional.of(publisher), Optional.empty(),
            true /* budget enforcement on */);

    {
        // The three code providers exist as rows (V7 backfill); the service resolves name→row.
        when(providerRepo.findByName("openai")).thenReturn(Optional.of(
                TestIds.provider(OPENAI_ID, "openai", "openai")));
        when(providerRepo.findByName("grok")).thenReturn(Optional.empty());
    }

    @Test
    void pagedReadLoadsOnlyPageProvidersAndReferencedSuccessors() {
        var row = new RegistryModel(OPENAI_ID, "retired");
        row.setLifecycle(dev.pointsman.gateway.registry.Lifecycle.RETIRED);
        row.setSuccessorModel("replacement");
        row.setContextWindow(128000);
        var successor = new RegistryModel(OPENAI_ID, "replacement");
        successor.setContextWindow(8000);
        var request = org.springframework.data.domain.PageRequest.of(0, 25);
        when(models.browse("retired", false, request)).thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(row), request, 1));
        when(providerRepo.findAllById(List.of(OPENAI_ID))).thenReturn(List.of(TestIds.provider(OPENAI_ID, "openai", "openai")));
        when(models.findByModelIdIn(List.of("replacement"))).thenReturn(List.of(successor));
        var page = service.page(0, 25, " RETIRED ", false);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().warnings()).isEqualTo(RegistryAdminService.narrowingFor(row, List.of(row, successor)));
        assertThat(page.items().getFirst().providerName()).isEqualTo("openai");
        verify(models, never()).findAll();
        verify(providerRepo, never()).findAll();
    }

    @Test
    void availabilityRejectsOversizedOrMalformedListsBeforeQuerying() {
        assertThat(service.availableIds(List.of())).isEmpty();
        assertThatThrownBy(() -> service.availableIds(java.util.Collections.nCopies(1001, "x"))).isInstanceOf(AdminException.class);
        assertThatThrownBy(() -> service.availableIds(java.util.Arrays.asList("ok", null))).isInstanceOf(AdminException.class);
        assertThatThrownBy(() -> service.availableIds(List.of("x".repeat(256)))).isInstanceOf(AdminException.class);
        verify(models, never()).availableIds(any());
    }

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
                .hasMessageContaining("register the provider first");   // dynamic providers are explicitly later
        verify(models, never()).save(any());
    }

    @Test
    void refusesRoutingPatternsWithTheRetirementReason() {
        // The dead-patterns finding: the door validated and stored patterns that nothing ran
        // (the only snapshot.routingPatterns() reader outside the registry package was a test).
        // An accepted-and-confirmed control that does nothing is the lying-controls class; the
        // honest door REFUSES the write and says why - even for a perfectly valid pattern.
        assertThatThrownBy(() -> service.create(req(b -> b.patterns = List.of("^gpt-.*"))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("retired");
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
        RegistryModel other = new RegistryModel(OPENAI_ID, "gpt-existing");
        other.setAliases(List.of("fast-model"));
        when(models.findAll()).thenReturn(List.of(other));

        assertThatThrownBy(() -> service.create(req(b -> b.aliases = List.of("fast-model"))))
                .isInstanceOf(AdminException.class).hasMessageContaining("already mapped");
        verify(models, never()).save(any());
    }

    /**
     * Review finding 8.4. The table's constraint is (provider_id, model_id) while the reader
     * requires GLOBALLY unique model ids and throws on a duplicate; the door checked only the same
     * provider, so posting gpt-4o under a second provider returned 201, and from that commit on
     * every reload failed identically and every later write reached nothing. The door now refuses
     * the exact rule its reader enforces, in the reader's own words.
     */
    @Test
    void refusesAModelIdThatAlreadyExistsUnderAnotherProvider() {
        RegistryModel elsewhere = new RegistryModel(java.util.UUID.randomUUID(), "gpt-4o");   // another provider's row
        when(models.findAll()).thenReturn(List.of(elsewhere));

        assertThatThrownBy(() -> service.create(req(b -> b.modelId = "gpt-4o")))
                .isInstanceOf(AdminException.class).hasMessageContaining("globally unique");
        verify(models, never()).save(any());
    }

    /**
     * Review finding 8.7, the door. A row for a code-backed provider cannot declare a feature its
     * adapter does not have: the Anthropic adapter's mapper drops tool calls and image parts, so a
     * claude row declaring tools cleared both capability gates and the caller got prose. The
     * vocabulary is the ADAPTER's own declaration, read through the directory - never a list typed
     * into the validator.
     */
    @Test
    void refusesACapabilityTheCodeBackedAdapterDoesNotHave() {
        java.util.UUID anthropicId = java.util.UUID.randomUUID();
        when(providerRepo.findByName("anthropic")).thenReturn(Optional.of(
                TestIds.provider(anthropicId, "anthropic", "anthropic")));
        dev.pointsman.gateway.routing.LlmProvider anthropic = mock(dev.pointsman.gateway.routing.LlmProvider.class);
        when(anthropic.name()).thenReturn("anthropic");
        when(anthropic.capabilities()).thenReturn(dev.pointsman.gateway.registry.AdapterCapabilities.textOnly());
        service.setAdapterCapabilities(dev.pointsman.gateway.registry.AdapterCapabilityDirectory.of(List.of(anthropic)));

        assertThatThrownBy(() -> service.create(req(b -> {
            b.provider = "anthropic"; b.modelId = "claude-sonnet-4-5";
            b.capabilities = java.util.Map.of("features", List.of("tools"));
        })))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("tools").hasMessageContaining("anthropic");
        verify(models, never()).save(any());

        // The same row without the false claim is a plain accept: the refusal is about the claim.
        service.create(req(b -> { b.provider = "anthropic"; b.modelId = "claude-sonnet-4-5"; }));
        verify(models).save(any());
    }

    /** Campaign 71: reasoning_effort is a closed vocabulary, and only an openai_compatible row can carry it. */
    @Test
    void aReasoningEffortIsAcceptedOnlyAsAClosedValueOnARowThatCarriesIt() {
        java.util.UUID rowId = java.util.UUID.randomUUID();
        when(providerRepo.findByName("openai-row")).thenReturn(Optional.of(
                TestIds.provider(rowId, "openai-row", "openai_compatible")));
        when(providerRepo.findByName("anthropic")).thenReturn(Optional.of(
                TestIds.provider(java.util.UUID.randomUUID(), "anthropic", "anthropic")));

        for (Object bad : List.of("LOW", " low", "extreme", 1, List.of("low"))) {
            assertThatThrownBy(() -> service.create(req(b -> {
                b.provider = "openai-row"; b.modelId = "gpt-5-mini";
                b.capabilities = java.util.Map.of("reasoning_effort", bad);
            }))).as(String.valueOf(bad)).isInstanceOf(AdminException.class).hasMessageContaining("reasoning_effort");
        }
        assertThatThrownBy(() -> service.create(req(b -> {
            b.provider = "anthropic"; b.modelId = "claude-haiku-4-5";
            b.capabilities = java.util.Map.of("reasoning_effort", "low");
        }))).isInstanceOf(AdminException.class).hasMessageContaining("anthropic").hasMessageContaining("reasoning_effort");
        assertThatThrownBy(() -> service.create(req(b -> {
            b.modelId = "gpt-code"; b.capabilities = java.util.Map.of("reasoning_effort", "low");   // code-backed openai
        }))).isInstanceOf(AdminException.class).hasMessageContaining("reasoning_effort");
        verify(models, never()).save(any());

        service.create(req(b -> {
            b.provider = "openai-row"; b.modelId = "gpt-5-mini";
            b.capabilities = java.util.Map.of("reasoning_effort", "low");
        }));
        verify(models).save(any());
    }

    @Test
    void thinkingModeIsClosedCarriedAndCannotConflictWithReasoningEffort() {
        java.util.UUID rowId = java.util.UUID.randomUUID();
        when(providerRepo.findByName("openai-row")).thenReturn(Optional.of(
                TestIds.provider(rowId, "openai-row", "openai_compatible")));
        when(providerRepo.findByName("anthropic")).thenReturn(Optional.of(
                TestIds.provider(java.util.UUID.randomUUID(), "anthropic", "anthropic")));
        for (Object bad : List.of("DISABLED", "auto", 1, List.of("disabled"))) {
            assertThatThrownBy(() -> service.create(req(b -> {
                b.provider = "openai-row"; b.modelId = "kimi-k2.6";
                b.capabilities = java.util.Map.of("thinking_mode", bad);
            }))).isInstanceOf(AdminException.class).hasMessageContaining("thinking_mode");
        }
        assertThatThrownBy(() -> service.create(req(b -> {
            b.provider = "anthropic"; b.modelId = "kimi-k2.6";
            b.capabilities = java.util.Map.of("thinking_mode", "disabled");
        }))).isInstanceOf(AdminException.class).hasMessageContaining("thinking_mode");
        assertThatThrownBy(() -> service.create(req(b -> {
            b.provider = "openai-row"; b.modelId = "kimi-k2.6";
            b.capabilities = java.util.Map.of("thinking_mode", "disabled", "reasoning_effort", "none");
        }))).isInstanceOf(AdminException.class).hasMessageContaining("cannot coexist");
        verify(models, never()).save(any());

        service.create(req(b -> {
            b.provider = "openai-row"; b.modelId = "kimi-k2.6";
            b.capabilities = java.util.Map.of("thinking_mode", "disabled");
        }));
        verify(models).save(any());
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
        Map<String, Object> capabilities = Map.of();
    }

    private static RegistryModelRequest req(java.util.function.Consumer<B> customize) {
        B b = new B();
        customize.accept(b);
        return new RegistryModelRequest(b.provider, b.modelId, b.aliases, b.input, b.output,
                128_000, null, b.capabilities, b.fallback, b.patterns, true, null, null);
    }
}
