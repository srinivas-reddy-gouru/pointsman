package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.registry.CapabilityVector;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The model kind, pinned at the one predicate both layers share and at the resolver that turns
 * it into a refusal.
 *
 * <p>{@code Feature.EMBEDDINGS} is the registry's way of saying a row produces vectors. It is the
 * one TWO-WAY claim in the capability schema: an embeddings request resolves only to a row that
 * claims it, and a chat request never resolves to one. The second half is the load-bearing one -
 * text is implicit, so without it a plain embeddings row would satisfy every text chat request
 * and be routed to as chat, answering a question with a vector. {@code missing} names the
 * direction, so the 400 says which way the mismatch went.
 */
class EmbeddingsCapabilityGateTest {

    private static final String VECTOR_MODEL = "text-embedding-3-small";
    private static final String CHAT_MODEL = "gpt-4o-mini";

    private static RegistrySnapshot.ModelEntry model(String id, Map<String, Object> capabilities) {
        return new RegistrySnapshot.ModelEntry("openai", id, null, null, null, null,
                capabilities, null, null, List.of());
    }

    private static RegistrySnapshot snapshot() {
        return new RegistrySnapshot(1L,
                Map.of(VECTOR_MODEL, model(VECTOR_MODEL, Map.of("features", List.of("embeddings"))),
                       CHAT_MODEL, model(CHAT_MODEL, Map.of("features", List.of("tools")))),
                Map.of(), Map.of(), Map.of());
    }

    private static EffectiveAllowSet everything(RegistrySnapshot snapshot) {
        return new EffectiveAllowSetCalculator(true).compute(
                TestBundles.bundle(null, true, null, null, null,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null),
                snapshot);
    }

    private static CapabilityVector vectorOf(RegistrySnapshot snapshot, String id) {
        return snapshot.models().get(id).capabilityVector();
    }

    // ── the predicate ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("a chat model does not satisfy an embeddings requirement, and says 'embeddings'")
    void aChatModelFailsAnEmbeddingsRequirement() {
        CapabilityVector chat = vectorOf(snapshot(), CHAT_MODEL);

        assertThat(chat.satisfies(Requirements.embeddings(10))).isFalse();
        assertThat(chat.missing(Requirements.embeddings(10))).containsExactly("embeddings");
    }

    @Test
    @DisplayName("an embeddings model does not satisfy a chat requirement, and says 'chat'")
    void anEmbeddingsModelFailsAChatRequirement() {
        CapabilityVector vector = vectorOf(snapshot(), VECTOR_MODEL);

        assertThat(vector.satisfies(Requirements.none()))
                .as("text is implicit, so this is the half that would otherwise be silently true")
                .isFalse();
        assertThat(vector.missing(Requirements.none())).containsExactly("chat");
    }

    @Test
    @DisplayName("each kind satisfies its own requirement - the flag narrows nothing else")
    void eachKindServesItsOwn() {
        RegistrySnapshot snapshot = snapshot();

        assertThat(vectorOf(snapshot, VECTOR_MODEL).satisfies(Requirements.embeddings(10))).isTrue();
        assertThat(vectorOf(snapshot, CHAT_MODEL).satisfies(Requirements.none())).isTrue();
        assertThat(vectorOf(snapshot, CHAT_MODEL).missing(Requirements.none())).isEmpty();
    }

    @Test
    @DisplayName("Gate 2 names the direction through the shared violation predicate")
    void gateTwoNamesTheDirection() {
        RegistrySnapshot snapshot = snapshot();
        EffectiveAllowSet allowSet = everything(snapshot);
        ResolutionOutcome.Target target = new ResolutionOutcome.Target(CHAT_MODEL,
                ResolutionOutcome.Reason.EXACT,
                new ResolutionOutcome.Disclosure(CHAT_MODEL, CHAT_MODEL,
                        List.of(ResolutionOutcome.Reason.EXACT)));

        PipelineContext chatRequest = new PipelineContext(snapshot, allowSet, Requirements.none(), target);
        assertThat(chatRequest.eligible(CHAT_MODEL)).isTrue();
        assertThat(chatRequest.violation(VECTOR_MODEL)).contains("requires(r)").contains("chat");

        PipelineContext vectorRequest = new PipelineContext(snapshot, allowSet,
                Requirements.embeddings(10), target);
        assertThat(vectorRequest.eligible(VECTOR_MODEL)).isTrue();
        assertThat(vectorRequest.violation(CHAT_MODEL)).contains("requires(r)").contains("embeddings");
    }

    // ── the resolver ───────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static ModelResolver resolver() {
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of(),
                null, null, null, false, Map.of());
        // Mockito's defaults: an Optional-returning method answers empty, so no group ever
        // matches and the semantic router is absent - resolution is by name and by E(r) alone.
        return new ModelResolver(routing, mock(CandidateResolver.class),
                (ObjectProvider<SemanticGroupRouter>) mock(ObjectProvider.class),
                new SimpleMeterRegistry());
    }

    private static ResolutionPolicy defaults() {
        return ResolutionPolicy.effective(ResolutionPolicy.UnknownModel.DEFAULT,
                ResolutionPolicy.OnDenied.DEFAULT, null, null);
    }

    @Test
    @DisplayName("a NAMED embeddings model under a chat request resolves NoCapable, missing 'chat'")
    void aNamedEmbeddingsModelUnderAChatRequestIsNoCapable() {
        RegistrySnapshot snapshot = snapshot();

        ResolutionOutcome outcome = resolver().resolve(
                new ModelResolver.RawModel(VECTOR_MODEL, null, null),
                Requirements.none(), everything(snapshot), snapshot, defaults());

        assertThat(outcome).isInstanceOf(ResolutionOutcome.NoCapable.class);
        ResolutionOutcome.NoCapable noCapable = (ResolutionOutcome.NoCapable) outcome;
        assertThat(noCapable.namedModel())
                .as("the caller named an ALLOWED model that cannot serve this shape: 400 with the "
                        + "model as evidence, never 403 and never a silent substitute")
                .isEqualTo(VECTOR_MODEL);
        assertThat(noCapable.missingCapabilities()).containsExactly("chat");
    }

    @Test
    @DisplayName("a NAMED chat model under an embeddings requirement resolves NoCapable, missing 'embeddings'")
    void aNamedChatModelUnderAnEmbeddingsRequirementIsNoCapable() {
        RegistrySnapshot snapshot = snapshot();

        ResolutionOutcome outcome = resolver().resolve(
                new ModelResolver.RawModel(CHAT_MODEL, null, null),
                Requirements.embeddings(10), everything(snapshot), snapshot, defaults());

        assertThat(outcome).isInstanceOf(ResolutionOutcome.NoCapable.class);
        ResolutionOutcome.NoCapable noCapable = (ResolutionOutcome.NoCapable) outcome;
        assertThat(noCapable.namedModel()).isEqualTo(CHAT_MODEL);
        assertThat(noCapable.missingCapabilities()).containsExactly("embeddings");
    }

    @Test
    @DisplayName("each kind, named under its own requirement, resolves exactly to itself")
    void eachKindResolvesToItself() {
        RegistrySnapshot snapshot = snapshot();
        EffectiveAllowSet allowSet = everything(snapshot);

        ResolutionOutcome vector = resolver().resolve(
                new ModelResolver.RawModel(VECTOR_MODEL, null, null),
                Requirements.embeddings(10), allowSet, snapshot, defaults());
        ResolutionOutcome chat = resolver().resolve(
                new ModelResolver.RawModel(CHAT_MODEL, null, null),
                Requirements.none(), allowSet, snapshot, defaults());

        assertThat(vector).isEqualTo(new ResolutionOutcome.Target(VECTOR_MODEL,
                ResolutionOutcome.Reason.EXACT,
                new ResolutionOutcome.Disclosure(VECTOR_MODEL, VECTOR_MODEL,
                        List.of(ResolutionOutcome.Reason.EXACT))));
        assertThat(chat).isInstanceOf(ResolutionOutcome.Target.class);
        assertThat(((ResolutionOutcome.Target) chat).modelId()).isEqualTo(CHAT_MODEL);
    }

    @Test
    @DisplayName("a blank model under an embeddings requirement with only chat rows allowed: NoCapable across A*")
    void aBlankEmbeddingsRequestWithNoVectorRowIsNoCapable() {
        RegistrySnapshot chatOnly = new RegistrySnapshot(1L,
                Map.of(CHAT_MODEL, model(CHAT_MODEL, Map.of())), Map.of(), Map.of(), Map.of());

        ResolutionOutcome outcome = resolver().resolve(
                new ModelResolver.RawModel("", null, null),
                Requirements.embeddings(10), everything(chatOnly), chatOnly, defaults());

        assertThat(outcome).isInstanceOf(ResolutionOutcome.NoCapable.class);
        ResolutionOutcome.NoCapable noCapable = (ResolutionOutcome.NoCapable) outcome;
        assertThat(noCapable.namedModel()).isNull();
        assertThat(noCapable.missingCapabilities()).containsExactly("embeddings");
    }

    // ── the row's own claim ─────────────────────────────────────────────────────

    @Test
    @DisplayName("the seed's params list can declare a vector model (the T-1 lesson, again)")
    void theSeedParamsListDeclaresEmbeddings() {
        CapabilityVector seeded = CapabilityVector.parse(
                Map.of("params", List.of("embeddings")), null, null);

        assertThat(seeded.features()).containsExactly(CapabilityVector.Feature.EMBEDDINGS);
        assertThat(seeded.satisfies(Requirements.embeddings(10))).isTrue();
    }

    @Test
    @DisplayName("the conflict list names every chat claim beside embeddings, and nothing otherwise")
    void theConflictListNamesBothSides() {
        CapabilityVector halfDeclared = CapabilityVector.parse(Map.of(
                "features", List.of("embeddings", "tools", "json_mode"),
                "input_modalities", List.of("text", "image")), null, null);
        CapabilityVector vectorOnly = CapabilityVector.parse(
                Map.of("features", List.of("embeddings")), null, null);
        CapabilityVector chat = CapabilityVector.parse(Map.of(
                "features", List.of("tools"), "input_modalities", List.of("text", "image")), null, null);

        assertThat(halfDeclared.embeddingsConflicts())
                .containsExactly("tools", "json_mode", "image_input");
        assertThat(vectorOnly.embeddingsConflicts()).isEmpty();
        assertThat(chat.embeddingsConflicts())
                .as("a chat row is not half-declared; the rule is about the embeddings claim")
                .isEmpty();
        assertThat(Set.copyOf(halfDeclared.features()))
                .as("read-path tolerance is unchanged: the vector still PARSES; only the write "
                        + "path refuses it")
                .contains(CapabilityVector.Feature.EMBEDDINGS, CapabilityVector.Feature.TOOLS);
    }
}
