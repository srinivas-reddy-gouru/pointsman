package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The closed learning loop, visible in the waterfall: a bandit-served request's reward is emitted
 * as a {@code bandit.reward} span PARENTED TO THE ORIGINATING REQUEST'S TRACE — the trace context
 * is captured at enqueue time on the request thread, the span is created seconds later on the
 * dispatch thread, and they still join. Decision id on the {@code route} span == decision id on
 * the reward span == the id the learner received.
 *
 * <p>Cache hits mirror {@code reportReward}'s no-op: a HIT trace has NO provider span and NO
 * reward span (the bandit never chose an arm for it — nothing was learned, nothing pretends
 * otherwise).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
@WithSemanticCache
class BanditRewardSpanTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    /** Separate stub for the policy learner — rewards must DELIVER (the span wraps delivery). */
    @RegisterExtension
    static WireMockExtension policyMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", policyMock::baseUrl);
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("pointsman.routing.groups.chat-bandit.strategy", () -> "bandit");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].model", () -> "gpt-4o-mini");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].weight", () -> "1");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired RewardReporter rewardReporter;
    @Autowired IdentityAdminService admin;

    /** Identified caller so the cache-hit pair shares a stable org scope (anon no longer caches, C-1). */
    private String rawKey;

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        String orgName = "Reward Span IT " + System.nanoTime();
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        rawKey = admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
        providerMock.resetAll();
        policyMock.resetAll();
        policyMock.stubFor(post(urlPathEqualTo("/policy/reward"))
                .willReturn(okJson("{\"status\":\"ok\"}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""")));
    }

    @Test
    void theRewardSpanLandsInTheOriginatingRequestsTraceWithTheSameDecisionId() {
        chat("Reward span joins its request trace, uniquely.");
        rewardReporter.awaitIdle(Duration.ofSeconds(5));

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().equals("bandit.reward"), Duration.ofSeconds(5));

        SpanData server = spans.stream().filter(s -> s.getName().startsWith("http post /v1"))
                .findFirst().orElseThrow();
        SpanData route = spans.stream().filter(s -> s.getName().equals("router.select"))
                .findFirst().orElseThrow();
        SpanData reward = spans.stream().filter(s -> s.getName().equals("bandit.reward"))
                .findFirst().orElseThrow();

        // The loop closes IN the request's trace: decide → serve → (queue) → reward, one traceId.
        assertThat(reward.getTraceId()).isEqualTo(server.getTraceId());
        assertThat(str(route, "pointsman.decision_id")).isNotNull();
        assertThat(str(reward, "pointsman.decision_id")).isEqualTo(str(route, "pointsman.decision_id"));
        assertThat(str(reward, "pointsman.arm")).isEqualTo("openai:gpt-4o-mini");
        assertThat(str(reward, "pointsman.provenance")).isEqualTo(str(route, "pointsman.provenance"));
        // O-4 (the O-2 handoff, renamed once): the reward is a SemConv GenAI evaluation score.
        assertThat(str(reward, "gen_ai.evaluation.name")).isEqualTo("bandit_reward");
        assertThat(Double.parseDouble(str(reward, "gen_ai.evaluation.score.value"))).isBetween(0.0, 1.0);
        // Rename-not-addition: the old pointsman.reward appears on NO span in the trace.
        assertThat(spans.stream().noneMatch(s -> str(s, "pointsman.reward") != null))
                .as("pointsman.reward is GONE — renamed to gen_ai.evaluation.score.value, not duplicated")
                .isTrue();
    }

    @Test
    void aCacheHitTraceHasNoProviderSpanAndNoRewardSpan() {
        chat("Identical prompt for the hit pair.");           // MISS — populates the cache
        rewardReporter.awaitIdle(Duration.ofSeconds(5));
        OtelTestSpanConfig.reset();

        ResponseEntity<String> hit = chat("Identical prompt for the hit pair.");   // HIT-L1
        assertThat(hit.getHeaders().getFirst("X-Cache")).startsWith("HIT");
        rewardReporter.awaitIdle(Duration.ofSeconds(2));

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));

        // The hit's trace: cache.lookup says HIT, and neither a provider nor a reward span exists.
        assertThat(spans.stream().filter(s -> s.getName().equals("cache.lookup"))
                .map(s -> str(s, "pointsman.cache")).toList()).containsExactly("HIT-L1");
        assertThat(spans.stream().noneMatch(s -> str(s, "gen_ai.operation.name") != null))
                .as("a cache hit calls no provider — no gen_ai span").isTrue();
        assertThat(spans.stream().noneMatch(s -> s.getName().equals("bandit.reward")))
                .as("a cache hit learns nothing — no reward span").isTrue();
    }

    /**
     * O-3 — the cross-service trace-continuity contract, proven AT THE WIRE: the async reward delivery
     * (queue → dispatch thread, possibly minutes later) reaches the policy service carrying a
     * {@code traceparent} whose trace-id IS the originating request's ({@code == X-Trace-Id}), injected
     * automatically by the instrumented WebClient because the delivery runs inside the captured context
     * ({@code emitInContext}). And in the tree, the reward's HTTP client span nests UNDER
     * {@code bandit.reward} (the O-3 scoping fix) — so a policy service running OTel auto-instrumentation
     * continues the request's trace with its decision math (the plan-doc §5 contract).
     *
     * <p><b>Mutation (flip-to-red):</b> deliver outside the captured context (null the
     * {@code p.traceContext()} argument at {@code RewardReporter}'s {@code emitInContext} call) — the
     * reward call roots a foreign trace (or none) → the trace-id equality here reddens.
     */
    @Test
    void rewardDeliveryCarriesTheOriginatingTraceAcrossTheWireToThePolicyService() {
        ResponseEntity<String> res = chat("Cross-service continuity, uniquely.");
        String xTraceId = res.getHeaders().getFirst("X-Trace-Id");
        assertThat(xTraceId).as("the request returned its trace id (§10a)").isNotNull();
        rewardReporter.awaitIdle(Duration.ofSeconds(5));

        // The WIRE: the policy service received the originating request's trace.
        List<com.github.tomakehurst.wiremock.verification.LoggedRequest> rewardCalls = policyMock.findAll(
                com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                        urlPathEqualTo("/policy/reward")));
        assertThat(rewardCalls).as("the reward was delivered").isNotEmpty();
        String traceparent = rewardCalls.get(0).getHeader("traceparent");
        assertThat(traceparent)
                .as("traceparent injected on the reward call (automatic — instrumented WebClient in scope)")
                .isNotNull();
        assertThat(traceparent.split("-")[1])
                .as("SAME trace-id: the learner stitches into the request's trace, not a foreign one")
                .isEqualTo(xTraceId);

        // The TREE: the reward's HTTP client span nests UNDER bandit.reward, same trace.
        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().equals("bandit.reward"), Duration.ofSeconds(5));
        SpanData reward = spans.stream().filter(s -> s.getName().equals("bandit.reward"))
                .findFirst().orElseThrow();
        assertThat(reward.getTraceId()).isEqualTo(xTraceId);
        assertThat(spans.stream().anyMatch(s ->
                s.getKind() == io.opentelemetry.api.trace.SpanKind.CLIENT
                        && s.getTraceId().equals(reward.getTraceId())
                        && s.getParentSpanContext().getSpanId().equals(
                                reward.getSpanContext().getSpanId())))
                .as("the reward HTTP client span is a CHILD of bandit.reward (O-3 scoping)")
                .isTrue();
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"chat-bandit","messages":[{"role":"user","content":"%s"}]}"""
                        .formatted(content), headers), String.class);
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
