package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.AllModelsUnavailableException;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Batch 55, review 54 F3: the main router conflated "this provider has no pool" with "this provider's pool has no usable
 * key". {@code select()} answered empty for both, the router cleared the credential, and the adapter took a missing
 * selection as permission to use its default client (the pool's first member) - a cooling, and possibly disabled, key,
 * sent silently. The cooling skip did not prevent it: with no healthy alternative the attempt was "the probe", and the
 * health filter keeps an all-unhealthy candidate list.
 *
 * <p>The providers here are recording fakes: each call records the credential the adapter would have used (MDC), so
 * "no provider call" and "only that member" are observed, not inferred. Sync and streaming both.
 */
class CredentialPoolExhaustionRouterTest {

    private static final UUID A1 = UUID.randomUUID();
    private static final UUID A2 = UUID.randomUUID();
    private static final UUID B1 = UUID.randomUUID();
    private static final RouteCandidate OPENAI = RouteCandidate.of("openai", "gpt-4o-mini");

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final Recording openai = new Recording("openai", "gpt-4o-mini");
    private final Recording anthropic = new Recording("anthropic", "claude-haiku-4-5");

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ── all members cooling ────────────────────────────────────────────────────────────────────────

    @Test
    void allMembersCoolingWithNoAlternativeMakesNoProviderCallSync() {
        Fixture f = fixture(true, false);
        coolAll(f.snapshot);

        assertThatThrownBy(() -> f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture()))
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).as("no key - cooling or default - was sent").isEmpty();
        assertThat(MDC.get(ModelRouter.PROVIDER_CREDENTIAL)).as("no credential left selected").isNull();
        assertThat(f.meters.counter("gateway.routing.credential_pool_unavailable").count()).isEqualTo(1.0);
    }

    @Test
    void allMembersCoolingWithNoAlternativeMakesNoProviderCallStreaming() {
        Fixture f = fixture(true, false);
        coolAll(f.snapshot);

        assertThatThrownBy(() -> f.router.stream(request(true), Map.of(), new RoutingOutcome.Capture()).collectList().block())
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).isEmpty();
    }

    @Test
    void allMembersCoolingFallsBackToTheNextProviderAndAttributesItsKey() {
        Fixture f = fixture(true, true);
        coolAll(f.snapshot);

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        f.router.complete(request(false), Map.of(), capture);

        assertThat(openai.calls).isEmpty();
        assertThat(anthropic.calls).containsExactly(B1.toString());
        assertThat(capture.servedProviderCredential()).isEqualTo(B1);
    }

    @Test
    void allMembersCoolingFallsBackStreaming() {
        Fixture f = fixture(true, true);
        coolAll(f.snapshot);

        List<ChatChunk> chunks = f.router.stream(request(true), Map.of(), new RoutingOutcome.Capture()).collectList().block();

        assertThat(chunks).isNotEmpty();
        assertThat(openai.calls).isEmpty();
        assertThat(anthropic.calls).containsExactly(B1.toString());
    }

    @Test
    void aConsistencyPinnedRequestIsNotProbedWithACoolingPoolEither() {
        // a single-member group under consistency: before the fix the cooling skip never applied (consistency always
        // probes) and the probe went out with the adapter's default key
        Fixture f = fixture(true, false);
        coolAll(f.snapshot);
        dev.pointsman.gateway.api.RouteDirectives consistency =
                dev.pointsman.gateway.api.RouteDirectives.parse("consistency", null, null, null);

        assertThatThrownBy(() -> f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture(), null, consistency))
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).as("no cooling or default key").isEmpty();
    }

    // ── one live member ────────────────────────────────────────────────────────────────────────────

    @Test
    void oneLiveMemberIsTheOnlyKeyUsedSyncAndStreaming() {
        Fixture f = fixture(true, false);
        f.pool.cooldown(OPENAI.id(), member(f.snapshot, A1));

        for (int i = 0; i < 4; i++) {
            f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture());
            f.router.stream(request(true), Map.of(), new RoutingOutcome.Capture()).collectList().block();
        }
        assertThat(openai.calls).hasSize(8).containsOnly(A2.toString());
    }

    // ── genuinely unpooled: unchanged ──────────────────────────────────────────────────────────────

    @Test
    void anUnpooledCoolingDeploymentWithNoAlternativeIsStillProbedAsDocumented() {
        Fixture f = fixture(false, false);
        cooldown.cooldown(OPENAI.id());

        ChatCompletionResponse r = f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture());

        assertThat(r).isNotNull();
        assertThat(openai.calls).as("the probe, with no credential selected").containsExactly("(none)");
    }

    // ── the race between the health filter and selection ──────────────────────────────────────────

    @Test
    void membersThatCoolAfterTheHealthFilterAreNotSentToSync() {
        Fixture f = fixture(true, false);
        // decide() ran the health filter with both members live; this observer runs after it and before the attempt
        f.router.setDecisionObservers(List.of((g, c, d, r, t, h) -> coolAll(f.snapshot)));

        assertThatThrownBy(() -> f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture()))
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).isEmpty();
    }

    @Test
    void membersThatCoolAfterTheHealthFilterAreNotSentToStreaming() {
        Fixture f = fixture(true, false);
        f.router.setDecisionObservers(List.of((g, c, d, r, t, h) -> coolAll(f.snapshot)));

        assertThatThrownBy(() -> f.router.stream(request(true), Map.of(), new RoutingOutcome.Capture()).collectList().block())
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).isEmpty();
    }

    @Test
    void disabledMembersAreNeverSelectedAndADisabledOnlyPoolIsNotSent() {
        Fixture f = fixture(true, false, false);   // both openai members disabled

        assertThatThrownBy(() -> f.router.complete(request(false), Map.of(), new RoutingOutcome.Capture()))
                .isInstanceOf(AllModelsUnavailableException.class);
        assertThat(openai.calls).isEmpty();
    }

    // ── fixtures ───────────────────────────────────────────────────────────────────────────────────

    private record Fixture(ModelRouter router, ProviderCredentialPool pool, RegistrySnapshot snapshot, SimpleMeterRegistry meters) { }

    private void coolAll(RegistrySnapshot snapshot) {
        ProviderCredentialPool p = new ProviderCredentialPool(cooldown, () -> snapshot, null, new SimpleMeterRegistry());
        p.cooldown(OPENAI.id(), member(snapshot, A1));
        p.cooldown(OPENAI.id(), member(snapshot, A2));
    }

    private static RegistrySnapshot.ProviderCredential member(RegistrySnapshot s, UUID id) {
        return s.providers().get("openai").providerCredentials().stream().filter(m -> id.equals(m.id())).findFirst().orElseThrow();
    }

    private Fixture fixture(boolean pooled, boolean withAnthropic) {
        return fixture(pooled, withAnthropic, true);
    }

    private Fixture fixture(boolean pooled, boolean withAnthropic, boolean openAiMembersEnabled) {
        RegistrySnapshot.ProviderEntry oa = new RegistrySnapshot.ProviderEntry(
                "openai", "openai_compatible", "https://api.openai.com", Map.of(), Map.of(), 30_000, true, "env:HOME", true,
                pooled ? List.of(new RegistrySnapshot.ProviderCredential(A1, "a1", "env:HOME", openAiMembersEnabled, true, null),
                                 new RegistrySnapshot.ProviderCredential(A2, "a2", "env:PATH", openAiMembersEnabled, true, null))
                       : List.of());
        RegistrySnapshot.ProviderEntry an = new RegistrySnapshot.ProviderEntry(
                "anthropic", "openai_compatible", "https://api.anthropic.com", Map.of(), Map.of(), 30_000, true, "env:PATH", true,
                List.of(new RegistrySnapshot.ProviderCredential(B1, "b1", "env:PATH", true, true, null)));
        RegistrySnapshot snapshot = new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(), Map.of("openai", oa, "anthropic", an));
        List<RoutingProperties.Candidate> candidates = new ArrayList<>(List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)));
        if (withAnthropic) candidates.add(new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1));
        RoutingProperties props = new RoutingProperties(List.of(), "openai",
                Map.of("chat-smart", new RoutingProperties.ModelGroup("priority", candidates)));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        ProviderCredentialPool pool = new ProviderCredentialPool(cooldown, () -> snapshot, null, new SimpleMeterRegistry());
        RouteFilterChain chain = new RouteFilterChain(
                List.of(new ConstraintFilter(TestRegistries.catalog(props, new PricingProperties(Map.of()),
                                new ModelAliasProperties(Map.of()), new CatalogProperties(Map.of()))),
                        new HealthFilter(breakers, cooldown, pool)), "");
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FallbackLadder ladder = new FallbackLadder(resolver, new DeploymentRegistry(), breakers, cooldown, pool, 5, true, true, 5);
        ModelRouter router = new ModelRouter(List.of(openai, anthropic),
                breakers, RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                new DeploymentRegistry(), chain, new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")),
                cooldown, null, null, null, ladder);
        router.setProviderCredentialPool(pool);
        router.setMeterRegistry(meters);
        return new Fixture(router, pool, snapshot, meters);
    }

    private static ChatCompletionRequest request(boolean stream) {
        return new ChatCompletionRequest("chat-smart", List.of(new ChatMessage("user", "hi")), null, null, stream);
    }

    /** A provider that records, per call, the credential the real adapter would have resolved (MDC). */
    private static final class Recording implements LlmProvider {
        final String name;
        final String model;
        final List<String> calls = new ArrayList<>();
        final AtomicReference<String> last = new AtomicReference<>();

        Recording(String name, String model) {
            this.name = name;
            this.model = model;
        }

        @Override public String name() { return name; }

        @Override public boolean supports(String m) { return model.equals(m); }

        @Override
        public ChatCompletionResponse complete(ChatCompletionRequest request) {
            record();
            return new ChatCompletionResponse("id", "chat.completion", 0L, model,
                    List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), new Usage(10, 5, 15));
        }

        @Override
        public Flux<ChatChunk> stream(ChatCompletionRequest request) {
            record();   // the adapter resolves its entry on the subscribing thread during construction
            return Flux.just(new ChatChunk("id", "chat.completion.chunk", 0L, model, List.of()));
        }

        private void record() {
            String c = MDC.get(ModelRouter.PROVIDER_CREDENTIAL);
            calls.add(c == null ? "(none)" : c);
        }
    }
}
