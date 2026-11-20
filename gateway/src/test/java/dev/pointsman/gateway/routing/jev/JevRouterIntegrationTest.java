package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import dev.pointsman.gateway.routing.CandidateResolver;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.DeploymentRegistry;
import dev.pointsman.gateway.routing.HealthFilter;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.routing.ModelRouter;
import dev.pointsman.gateway.routing.ProviderCredentialPool;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import dev.pointsman.gateway.routing.RouteFilterChain;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.TestLadders;
import dev.pointsman.gateway.routing.WhenExpressionEvaluator;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The REAL {@link ModelRouter} wired with the REAL {@link JevStrategy} over a fake transport.
 *
 * <p>{@code ModelRouterGroupTest} proves the router's contract with an anonymous strategy named
 * "jev"; {@code JevRoutingTest} proves the strategy against a hand-built context. Neither proves
 * the seam between them, which is where the tools convention and the memo wiring live. This does:
 * one remote call per request across two router invocations that share a capture (the admission
 * re-entry shape), zero calls on every forbidden input, the hint, the family-preference precedence,
 * and that a ranking can never resurrect a candidate the filters removed.
 */
class JevRouterIntegrationTest {

    private final LlmProvider openAi = mock(LlmProvider.class);
    private final LlmProvider anthropic = mock(LlmProvider.class);
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final AtomicInteger calls = new AtomicInteger();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ModelRouter router;

    @BeforeEach
    void wire() throws Exception {
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, "tenant-a");
        when(openAi.name()).thenReturn("openai");
        when(anthropic.name()).thenReturn("anthropic");
        when(openAi.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropic.complete(any())).thenReturn(response("claude-haiku-4-5"));
        router = router(JevRoutingTest.properties("task-models.code[0]", "claude-haiku-4-5", "task-models.code[1]", "gpt-4o-mini"),
                bytes -> { calls.incrementAndGet(); return JevRoutingTest.reply(JevRoutingTest.response("code", 1)); });
    }

    @AfterEach
    void clear() { MDC.clear(); }

    private ModelRouter router(JevProperties properties, JevTransport transport) {
        var classifier = new JevClassifier(properties, transport, new ObjectMapper(), meters);
        var jev = new JevStrategy(properties, classifier, meters);
        // Three candidates over two providers, so removing anthropic still leaves a CHOICE (two
        // distinct openai models) and the classifier genuinely runs against a ranking whose top
        // pick is gone; with two candidates the health filter would leave one model and the
        // strategy would - correctly - skip with single_model and never call (pinned below).
        List<RoutingProperties.Candidate> three = List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1),
                new RoutingProperties.Candidate("openai", "gpt-4o", 1));
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of(
                "premium", new RoutingProperties.ModelGroup("jev", three, "cheap", null, null, null, null),
                "cheap", new RoutingProperties.ModelGroup("jev", three),
                "pair", new RoutingProperties.ModelGroup("jev", three.subList(0, 2)),
                "solo", new RoutingProperties.ModelGroup("jev", List.of(three.getFirst()))));
        CandidateResolver resolver = new CandidateResolver(routing, new WhenExpressionEvaluator());
        CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
        RouteFilterChain chain = new RouteFilterChain(
                List.of(new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        return new ModelRouter(List.of(openAi, anthropic), breakers,
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, new RoutingStrategyRegistry(List.of(new PriorityStrategy(), jev), "priority"),
                new DeploymentRegistry(), chain, new ProviderHealthRegistry(routing), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
    }

    private static ChatCompletionRequest request(String group) {
        return new ChatCompletionRequest(group, List.of(new ChatMessage("user", "Write a Java sort.")), null, null, false);
    }

    private static ChatCompletionRequest requestWithTools(String group) {
        return new ChatCompletionRequest(group, List.of(new ChatMessage("user", "Write a Java sort.")), null, null, false,
                null, List.of(new ToolDefinition("function", null)), null, null);
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id", "chat.completion", 1700000000L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")), new Usage(10, 5, 15));
    }

    @Test void theClassificationSelectsARankedModelThatIsNotFirstInTheGroup() {
        var capture = new RoutingOutcome.Capture();
        var served = router.complete(request("premium"), Map.of(), capture);
        assertThat(served.model()).isEqualTo("claude-haiku-4-5");
        assertThat(calls).hasValue(1);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_classified_code");
        assertThat(capture.get().strategy()).isEqualTo(JevStrategy.NAME);
    }

    @Test void oneRequestCostsOneCallAcrossTwoRouterInvocationsThatShareItsCapture() {
        // The admission stage re-enters the router for a downgrade tier with the SAME capture;
        // the memo lives on the capture, so the second decision reads, never re-asks.
        var capture = new RoutingOutcome.Capture();
        router.complete(request("premium"), Map.of(), capture);
        router.complete(request("cheap"), Map.of(), capture);
        assertThat(calls).hasValue(1);
        router.complete(request("cheap"), Map.of(), new RoutingOutcome.Capture());
        assertThat(calls).as("a different request is a different memo").hasValue(2);
    }

    @Test void aFailedAssessmentIsMemoizedTooAndNeverRetriedOnTheNextTier() {
        var failing = router(JevRoutingTest.properties("task-models.code[0]", "claude-haiku-4-5"),
                bytes -> { calls.incrementAndGet(); throw new TimeoutException(); });
        var capture = new RoutingOutcome.Capture();
        var served = failing.complete(request("premium"), Map.of(), capture);
        assertThat(served.model()).as("fallback is the first candidate").isEqualTo("gpt-4o-mini");
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_timeout");
        failing.complete(request("cheap"), Map.of(), capture);
        assertThat(calls).as("the timeout was remembered, not retried").hasValue(1);
    }

    @Test void declaredToolsSkipClassificationWithTheirOwnReasonAndNoCall() {
        var capture = new RoutingOutcome.Capture();
        var served = router.complete(requestWithTools("premium"), Map.of(), capture);
        assertThat(served.model()).isEqualTo("gpt-4o-mini");
        assertThat(calls).hasValue(0);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_tools_declared");
        assertThat(meters.get("pointsman.jev.decisions").tag("reason", "tools_declared").counter().count()).isEqualTo(1);
        assertThat(meters.find("pointsman.jev.invocations").counter()).as("no invocation, so no invocation outcome").isNull();
    }

    @Test void aValidatedHintAppliesTheRankingWithoutACall() {
        MDC.put(ModelRouter.TASK_TYPE, "code");
        var capture = new RoutingOutcome.Capture();
        assertThat(router.complete(request("premium"), Map.of(), capture).model()).isEqualTo("claude-haiku-4-5");
        assertThat(calls).hasValue(0);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_hint_code");
    }

    @Test void aTenantOutsideTheAllowlistAndASingleModelGroupMakeNoCall() {
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, "tenant-b");
        var capture = new RoutingOutcome.Capture();
        assertThat(router.complete(request("premium"), Map.of(), capture).model()).isEqualTo("gpt-4o-mini");
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_tenant_not_allowed");
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, "tenant-a");
        var solo = new RoutingOutcome.Capture();
        assertThat(router.complete(request("solo"), Map.of(), solo).model()).isEqualTo("gpt-4o-mini");
        assertThat(solo.get().provenance()).isEqualTo("jev_task-v1_single_model");
        assertThat(calls).hasValue(0);
    }

    @Test void familyPreferenceDecidesBeforeTheStrategyRunsAtAll() {
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "openai");
        var capture = new RoutingOutcome.Capture();
        assertThat(router.complete(request("premium"), Map.of(), capture).model()).isEqualTo("gpt-4o-mini");
        assertThat(calls).hasValue(0);
        assertThat(capture.get().strategy()).isEqualTo("family-preference");
    }

    @Test void aRankingCannotResurrectACandidateTheHealthFilterRemoved() {
        // The ranking for code names ONLY claude; claude's breaker is open, so the filter chain
        // removed it before the strategy saw the list. Two openai models remain: a real choice,
        // so the classifier runs - and its ranking has nothing eligible to pick.
        var onlyClaude = router(JevRoutingTest.properties("task-models.code[0]", "claude-haiku-4-5"),
                bytes -> { calls.incrementAndGet(); return JevRoutingTest.reply(JevRoutingTest.response("code", 1)); });
        breakers.circuitBreaker("anthropic").transitionToOpenState();
        var capture = new RoutingOutcome.Capture();
        var served = onlyClaude.complete(request("premium"), Map.of(), capture);
        assertThat(served.model()).as("claude is ranked first for code but its breaker is open").isEqualTo("gpt-4o-mini");
        assertThat(calls).as("the classifier ran; only its ranking had nothing eligible to pick").hasValue(1);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_no_task_match");
        assertThat(capture.get().armId()).doesNotContain("anthropic");
    }

    @Test void aHintWhoseRankingNamesNothingEligibleIsItsOwnReasonAndStillMakesNoCall() {
        // The classified path's no_task_match implies an invocation; the hint path's must not, or the
        // telemetry-consistency alert reads a hinted request with no eligible ranking as a lost call.
        var onlyClaude = router(JevRoutingTest.properties("task-models.code[0]", "claude-haiku-4-5"),
                bytes -> { calls.incrementAndGet(); throw new AssertionError("network"); });
        breakers.circuitBreaker("anthropic").transitionToOpenState();
        MDC.put(ModelRouter.TASK_TYPE, "code");
        var capture = new RoutingOutcome.Capture();
        assertThat(onlyClaude.complete(request("premium"), Map.of(), capture).model()).isEqualTo("gpt-4o-mini");
        assertThat(calls).hasValue(0);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_hint_no_task_match");
        assertThat(JevReason.HINT_NO_TASK_MATCH.label()).matches("hint_.*");
    }

    @Test void aFilterThatLeavesOneModelMeansNoCallAtAll() {
        // Same open breaker, two-candidate group: one distinct model remains, there is nothing to
        // choose between, and the strategy skips BEFORE any classification - zero exports.
        breakers.circuitBreaker("anthropic").transitionToOpenState();
        var capture = new RoutingOutcome.Capture();
        assertThat(router.complete(request("pair"), Map.of(), capture).model()).isEqualTo("gpt-4o-mini");
        assertThat(calls).hasValue(0);
        assertThat(capture.get().provenance()).isEqualTo("jev_task-v1_single_model");
    }
}
