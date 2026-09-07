package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T-5 — the V11 write-time contract: REQ-REG-02 (closed capability schema — unknown keys AND
 * unknown values are 400s naming the offender), REQ-REG-03 (monotonic lifecycle; an update
 * omitting {@code lifecycle} reads ACTIVE, so the accidental un-retire is refused), REQ-REG-04
 * (DEPRECATED needs a retirement date; RETIRED needs a successor or the explicit ack; successor
 * edges exist, never chain, never self-reference). Same style as {@link RegistryAdminServiceTest}:
 * every rejection proves the row never reached the repository.
 */
class RegistryLifecycleAdminTest {

    private static final UUID OPENAI_ID = UUID.randomUUID();

    private final RegistryModelRepository models = mock(RegistryModelRepository.class);
    private final RegistryVersionRepository versions = mock(RegistryVersionRepository.class);
    private final RegistryProviderRepository providerRepo = mock(RegistryProviderRepository.class);
    private final AdminAuditor auditor = mock(AdminAuditor.class);
    private final RegistryChangePublisher publisher = mock(RegistryChangePublisher.class);

    private final RegistryAdminService service = new RegistryAdminService(
            models, providerRepo, versions, auditor, Optional.of(publisher), Optional.empty(), true);

    {
        when(providerRepo.findByName("openai")).thenReturn(Optional.of(
                TestIds.provider(OPENAI_ID, "openai", "openai")));
    }

    // ── REQ-REG-04: state prerequisites ────────────────────────────────────────

    @Test
    void deprecatedWithoutARetirementDateIsRefused() {
        assertThatThrownBy(() -> service.create(req(b -> b.lifecycle = Lifecycle.DEPRECATED)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("requires retirement_date");
        verify(models, never()).save(any());
    }

    @Test
    void retiredWithoutASuccessorNeedsTheExplicitAck() {
        assertThatThrownBy(() -> service.create(req(b -> b.lifecycle = Lifecycle.RETIRED)))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("no_successor_ack");
        verify(models, never()).save(any());

        // The ack is the deliberate statement — with it the write proceeds.
        service.create(req(b -> { b.lifecycle = Lifecycle.RETIRED; b.ack = true; }));
        verify(models).save(any());
    }

    @Test
    void aSuccessorMustExistMustNotBeRetiredAndMustNotBeSelf() {
        assertThatThrownBy(() -> service.create(req(b -> {
            b.lifecycle = Lifecycle.RETIRED;
            b.successor = "ghost";
        }))).isInstanceOf(AdminException.class).hasMessageContaining("resolves to nothing");

        RegistryModel retired = new RegistryModel(OPENAI_ID, "m-dead");
        retired.setLifecycle(Lifecycle.RETIRED);
        when(models.findAll()).thenReturn(List.of(retired));
        assertThatThrownBy(() -> service.create(req(b -> {
            b.lifecycle = Lifecycle.RETIRED;
            b.successor = "m-dead";
        }))).isInstanceOf(AdminException.class)
                .hasMessageContaining("successors never chain");

        assertThatThrownBy(() -> service.create(req(b -> {
            b.lifecycle = Lifecycle.RETIRED;
            b.successor = b.modelId;
        }))).isInstanceOf(AdminException.class)
                .hasMessageContaining("must not reference the model itself");

        verify(models, never()).save(any());
    }

    // ── the model kind: an embeddings row is whole or refused ──────────────────

    @Test
    void anEmbeddingsRowCannotAlsoClaimChatCapabilities() {
        // Half-declared: excluded from chat by the two-way rule, yet dressed as chat-capable on
        // the row. Refused NAMING both sides, so the operator sees the contradiction, not a code.
        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("features", List.of("embeddings", "tools")))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("features: [embeddings]")
                .hasMessageContaining("tools");
        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("features", List.of("embeddings"),
                        "input_modalities", List.of("text", "image")))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("features: [embeddings]")
                .hasMessageContaining("image_input");
        verify(models, never()).save(any());
    }

    @Test
    void anEmbeddingsRowAloneIsAccepted() {
        service.create(req(b -> b.caps = Map.of("features", List.of("embeddings"))));
        verify(models).save(any());
    }

    // ── an embeddings row has no fallback, and no place in a substitution set ──

    @Test
    void anEmbeddingsRowCannotCarryAFallbackModel() {
        // The edge is either nothing (the same model) or the corruption (a different one), and
        // the router refuses to walk it either way - so storing it would configure a promise the
        // data plane declines to keep.
        assertThatThrownBy(() -> service.create(req(b -> {
            b.caps = Map.of("features", List.of("embeddings"));
            b.fallback = "text-embedding-3-large";
        }))).isInstanceOf(AdminException.class)
                .hasMessageContaining("fallback_model")
                .hasMessageContaining("text-embedding-3-large")
                .hasMessageContaining("never falls to");

        // ...and the same refusal when the target DOES resolve: the refusal is about the edge
        // existing at all, so it speaks before the resolvability check rather than after it.
        RegistryModel live = new RegistryModel(OPENAI_ID, "gpt-4o-mini");
        live.setEnabled(true);
        when(models.findAll()).thenReturn(List.of(live));
        assertThatThrownBy(() -> service.create(req(b -> {
            b.caps = Map.of("features", List.of("embeddings"));
            b.fallback = "gpt-4o-mini";
        }))).isInstanceOf(AdminException.class).hasMessageContaining("never falls to");
        verify(models, never()).save(any());
    }

    @Test
    void aChatRowKeepsItsFallbackModel() {
        RegistryModel target = new RegistryModel(OPENAI_ID, "gpt-4o-mini");
        target.setEnabled(true);
        when(models.findAll()).thenReturn(List.of(target));

        service.create(req(b -> b.fallback = "gpt-4o-mini"));

        verify(models).save(any());
    }

    @Test
    void anEmbeddingsRowCannotJoinARouteSetThatNamesAnotherModel() {
        // A route set exists so a strategy can substitute between arms on outcome. An embeddings
        // model has no reward signal and cannot be substituted, so joining a mixed set asks for
        // exactly what the router prevents.
        service.setRoutingProperties(routing(List.of(
                new RoutingProperties.Candidate("openai", "text-embedding-3-small", 1),
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1))));

        assertThatThrownBy(() -> service.create(req(b -> {
            b.modelId = "text-embedding-3-small";
            b.caps = Map.of("features", List.of("embeddings"));
        }))).isInstanceOf(AdminException.class)
                .hasMessageContaining("route set(s) [mixed-arena]")
                .hasMessageContaining("cannot be substituted");
        verify(models, never()).save(any());
    }

    @Test
    void anEmbeddingsRowMayJoinASetOfItsOwnDEPLOYMENTS() {
        // The same model under two providers is not a substitution set - it is the deployment set
        // the ladder is allowed to fall between, and refusing it would forbid the only way to
        // express a second deployment of one embeddings model.
        service.setRoutingProperties(routing(List.of(
                new RoutingProperties.Candidate("openai", "text-embedding-3-small", 1),
                new RoutingProperties.Candidate("azure", "text-embedding-3-small", 1))));

        service.create(req(b -> {
            b.modelId = "text-embedding-3-small";
            b.caps = Map.of("features", List.of("embeddings"));
        }));

        verify(models).save(any());
    }

    private static RoutingProperties routing(List<RoutingProperties.Candidate> candidates) {
        return new RoutingProperties(List.of(), "openai", Map.of("mixed-arena",
                new RoutingProperties.ModelGroup("priority", candidates)));
    }

    // ── REQ-REG-03: monotonicity ───────────────────────────────────────────────

    @Test
    void lifecycleNeverMovesBackwardsAndOmittingItReadsActive() {
        UUID id = UUID.randomUUID();
        RegistryModel row = new RegistryModel(OPENAI_ID, "gpt-new");
        row.setLifecycle(Lifecycle.DEPRECATED);
        when(models.findById(id)).thenReturn(Optional.of(row));

        // Explicit regression refused…
        assertThatThrownBy(() -> service.update(id, req(b -> {
            b.lifecycle = Lifecycle.LEGACY;
            b.retirement = Instant.parse("2027-01-01T00:00:00Z");
        }))).isInstanceOf(AdminException.class).hasMessageContaining("may not move backwards");
        // …and so is the ACCIDENTAL one: a request omitting lifecycle reads ACTIVE.
        assertThatThrownBy(() -> service.update(id, req(b -> { })))
                .isInstanceOf(AdminException.class).hasMessageContaining("may not move backwards");
        verify(models, never()).save(any());

        // Forward is fine, and the response carries the V11 fields.
        var response = service.update(id, req(b -> { b.lifecycle = Lifecycle.RETIRED; b.ack = true; }));
        assertThat(response.lifecycle()).isEqualTo(Lifecycle.RETIRED);
        verify(models).save(row);
        verify(versions).bump();   // same mutation tail as every write (registry_version moves)
    }

    @Test
    void sendingTheCurrentStateIsANoOpTransitionAndAllowed() {
        UUID id = UUID.randomUUID();
        RegistryModel row = new RegistryModel(OPENAI_ID, "gpt-new");
        row.setLifecycle(Lifecycle.DEPRECATED);
        when(models.findById(id)).thenReturn(Optional.of(row));

        service.update(id, req(b -> {
            b.lifecycle = Lifecycle.DEPRECATED;
            b.retirement = Instant.parse("2027-01-01T00:00:00Z");
        }));
        verify(models).save(row);
    }

    // ── REQ-REG-02: the closed capability schema ───────────────────────────────

    @Test
    void anUnknownCapabilityKeyIsA400NamingTheOffender() {
        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("visioon", List.of("image")))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown capability key 'visioon'");
        verify(models, never()).save(any());
    }

    @Test
    void anUnknownCapabilityValueIsA400NamingTheOffender() {
        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("input_modalities", List.of("text", "imagee")))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown capability value 'imagee'");

        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("features", List.of("toools")))))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("unknown capability value 'toools'");

        // Non-array shapes are refused too — the schema is arrays-of-enums, nothing else.
        assertThatThrownBy(() -> service.create(req(b ->
                b.caps = Map.of("features", "tools"))))
                .isInstanceOf(AdminException.class).hasMessageContaining("must be an array");
        verify(models, never()).save(any());
    }

    @Test
    void tierIsAScalarStringInTheWriteSchema() {
        // Slice ② addition: the ladder's tier attribute is authorable (string), and only a string.
        service.create(req(b -> b.caps = Map.of("tier", "balanced")));
        verify(models).save(any());
        assertThatThrownBy(() -> service.create(req(b -> {
            b.modelId = "gpt-new-2";
            b.caps = Map.of("tier", List.of("balanced"));
        }))).isInstanceOf(AdminException.class).hasMessageContaining("'tier' must be a string");
    }

    @Test
    void theFullSchemaV1VocabularyIsAccepted() {
        service.create(req(b -> b.caps = Map.of(
                "input_modalities", List.of("text", "image", "audio", "pdf"),
                "output_modalities", List.of("text"),
                "features", List.of("tools", "parallel_tools", "json_mode",
                        "structured_outputs", "reasoning", "streaming"))));
        verify(models).save(any());
    }

    // ── Fixture ────────────────────────────────────────────────────────────────

    private static final class B {
        String modelId = "gpt-new";
        Lifecycle lifecycle = null;
        Instant retirement = null;
        String successor = null;
        boolean ack = false;
        Map<String, Object> caps = Map.of();
        String fallback = null;
    }

    private static RegistryModelRequest req(java.util.function.Consumer<B> customize) {
        B b = new B();
        customize.accept(b);
        return new RegistryModelRequest("openai", b.modelId, null,
                new BigDecimal("0.000150"), new BigDecimal("0.000600"), 128_000, null,
                b.caps, b.fallback, null, true, null, null,
                b.lifecycle, b.retirement, b.successor, null, b.ack, null, null);
    }
}
