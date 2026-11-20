package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import dev.pointsman.gateway.tenancy.UsageRecorder;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Arc G phase 4: which outbound KEY paid for this request.
 *
 * <p>This is the piece that makes the arc's stated purpose real. Two keys on two accounts return
 * identical completions and are indistinguishable in every existing record, so without a column
 * naming the one that served, "cost attribution across accounts" is a sentence rather than a
 * capability.
 *
 * <p>The identity is the member's UUID and not its {@code credential_ref}, per the phase-0 ruling:
 * an operator renaming an env var would otherwise silently break correlation across every
 * historical row, which is the failure mode a stable id exists to prevent.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProviderCredentialAttributionTest {

    private static final UUID OPENAI_KEY = UUID.randomUUID();
    private static final UUID ANTHROPIC_KEY = UUID.randomUUID();

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;

    private final UsageEventRepository repo = mock(UsageEventRepository.class);
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final DeploymentRegistry deployments = new DeploymentRegistry();

    // ── the ledger half ───────────────────────────────────────────────────────

    /**
     * M-THE-LEDGER-ROW-NAMES-THE-KEY-THAT-SERVED. The column exists and carries the member id, so
     * two keys on two accounts can finally have their spend told apart.
     */
    @Test
    void M_THE_LEDGER_ROW_NAMES_THE_KEY_THAT_SERVED() {
        recorder().recordNewPath(bundle(), "gpt-4o-mini", new Usage(1000, 500, 1500),
                new BigDecimal("0.00045"), false, null, 12L, OPENAI_KEY);

        assertThat(saved().getProviderCredentialId()).isEqualTo(OPENAI_KEY);
    }

    /**
     * M-NULL-MEANS-PRE-MIGRATION-AND-STAYS-THAT-WAY. The column is nullable so that every existing
     * row stays valid, which makes null a DISCRIMINATOR: a null row is one written before pools
     * could be attributed. That only holds if pool traffic always fills it, so the one shape
     * allowed to write null is the one that genuinely has no member - a provider expressing no
     * credentials, which is every code-backed vendor.
     */
    @Test
    void M_NULL_MEANS_PRE_MIGRATION_AND_STAYS_THAT_WAY() {
        recorder().recordNewPath(bundle(), "gpt-4o-mini", new Usage(10, 5, 15),
                BigDecimal.ONE, false, null, 12L, null);

        assertThat(saved().getProviderCredentialId()).isNull();
    }

    // ── the plumbing half ─────────────────────────────────────────────────────

    /**
     * M-THE-ROUTER-RECORDS-THE-SERVING-KEY. The id has to reach the controller from the router,
     * and it rides the per-request {@link RoutingOutcome.Capture} rather than MDC.
     *
     * <p>MDC is where the router already puts it for the adapter to read, and MDC is exactly the
     * wrong carrier for this one: the streaming ledger write happens in {@code doFinally} on a
     * Reactor thread where the request-bound ThreadLocal is empty - the same reason the trace id
     * and the receipt timestamp are both captured on the request thread and passed down. The
     * Capture is a plain per-request object, so it reads correctly from either thread.
     */
    @Test
    void M_THE_ROUTER_RECORDS_THE_SERVING_KEY() {
        ModelRouter router = router();
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(request("chat-smart"), Map.of(), capture);

        assertThat(capture.servedProviderCredential()).isEqualTo(OPENAI_KEY);
    }

    /**
     * M-A-FALLBACK-SERVE-ATTRIBUTES-THE-KEY-THAT-SERVED. The ledger's twin of the reward's
     * wrong-arm invariant: spend lands on the key that actually paid, never on the one that was
     * tried first and failed. The first rung 429s onto a different provider with a different key,
     * and the row must name the second.
     */
    @Test
    void M_A_FALLBACK_SERVE_ATTRIBUTES_THE_KEY_THAT_SERVED() {
        ModelRouter router = router();
        when(openAiProvider.complete(any()))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(request("chat-smart"), Map.of(), capture);

        assertThat(capture.servedProviderCredential()).isEqualTo(ANTHROPIC_KEY);
    }

    /**
     * M-ATTRIBUTION-SURVIVES-A-ROTATION. The whole reason the identity is the UUID. Rotate the
     * member's {@code credential_ref} - a new secret, quite possibly a new env var name - and the
     * id it correlates on does not move, so historical rows keep their referent and this request
     * joins them. Keyed on the ref, every row written before the rotation would orphan.
     */
    @Test
    void M_ATTRIBUTION_SURVIVES_A_ROTATION() {
        ModelRouter router = router(rotatedSnapshot());
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(request("chat-smart"), Map.of(), capture);

        assertThat(capture.servedProviderCredential()).isEqualTo(OPENAI_KEY);
    }

    /**
     * M-A-PROVIDER-WITH-NO-POOL-ATTRIBUTES-NOTHING. The code-backed vendors hold their key as a
     * Spring AI property rather than a row, so there is no member and nothing honest to record.
     * Inventing one - the provider's own id, say - would make null stop meaning "pre-migration"
     * and make the discriminator useless.
     */
    @Test
    void M_A_PROVIDER_WITH_NO_POOL_ATTRIBUTES_NOTHING() {
        ModelRouter router = router(noPoolSnapshot());
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(request("chat-smart"), Map.of(), capture);

        assertThat(capture.servedProviderCredential()).isNull();
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private UsageEvent saved() {
        ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(repo).save(captor.capture());
        return captor.getValue();
    }

    private UsageRecorder recorder() {
        return new UsageRecorder(repo, TestRegistries.seeded(
                new CatalogProperties(Map.of()), null, null, null,
                new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2")));
    }

    private static IdentityBundle bundle() {
        return dev.pointsman.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
    }

    private static RegistrySnapshot snapshot(String openAiRef, String anthropicRef,
                                             boolean pools) {
        RegistrySnapshot.ProviderEntry openai = new RegistrySnapshot.ProviderEntry(
                "openai", "openai_compatible", "https://api.openai.com",
                Map.of(), Map.of(), 30_000, true, openAiRef, true,
                pools ? List.of(new RegistrySnapshot.ProviderCredential(
                        OPENAI_KEY, "primary", openAiRef, true, true, null)) : List.of());
        RegistrySnapshot.ProviderEntry anthropic = new RegistrySnapshot.ProviderEntry(
                "anthropic", "openai_compatible", "https://api.anthropic.com",
                Map.of(), Map.of(), 30_000, true, anthropicRef, true,
                pools ? List.of(new RegistrySnapshot.ProviderCredential(
                        ANTHROPIC_KEY, "primary", anthropicRef, true, true, null)) : List.of());
        return new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(),
                Map.of("openai", openai, "anthropic", anthropic));
    }

    private static RegistrySnapshot poolSnapshot()    { return snapshot("env:HOME", "env:PATH", true); }
    /** The SAME member ids, a different secret behind each - what a rotation leaves. */
    private static RegistrySnapshot rotatedSnapshot() { return snapshot("env:SHELL", "env:USER", true); }
    private static RegistrySnapshot noPoolSnapshot()  { return snapshot("env:HOME", "env:PATH", false); }

    private ModelRouter router() {
        return router(poolSnapshot());
    }

    private ModelRouter router(RegistrySnapshot snapshot) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("priority", List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        RoutingProperties props = new RoutingProperties(List.of(), "openai",
                Map.of("chat-smart", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");

        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        ProviderCredentialPool pool = new ProviderCredentialPool(
                cooldown, () -> snapshot, null, new SimpleMeterRegistry());
        RouteFilterChain chain = new RouteFilterChain(
                List.of(new ConstraintFilter(TestRegistries.catalog(props,
                                new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
                                new CatalogProperties(Map.of()))),
                        new HealthFilter(breakers, cooldown, pool)), "");
        ModelRouter router = new ModelRouter(List.of(openAiProvider, anthropicProvider),
                breakers, RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, new RoutingStrategyRegistry(List.of(new PriorityStrategy()), "priority"),
                deployments, chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
        router.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        router.setProviderCredentialPool(pool);
        return router;
    }

    private static ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(model, List.of(new ChatMessage("user", "hi")),
                null, null, false);
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id", "chat.completion", 0L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")),
                new Usage(10, 5, 15));
    }
}
