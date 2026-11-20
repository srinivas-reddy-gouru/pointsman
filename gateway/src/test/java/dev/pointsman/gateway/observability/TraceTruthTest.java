package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * O-6 Q1 + Q2 — the trace-TRUTH gate under fallback. The whole point: a green "the span has a model
 * attribute" is worthless if the attribute is the WRONG model. So this runs a CROSS-MODEL fallback
 * (request {@code tt-req} → fails → family sibling {@code tt-served} answers) where served ≠ requested,
 * and asserts the four served-model artifacts AGREE on the model that ACTUALLY answered.
 *
 * <p>Why cross-model matters (the Phase-0 catch): the O-1/O-5 {@code m-dual} fixture is a SAME-model
 * fallback (both deployments serve "m-dual"), so served == requested and a served-model-correctness test
 * on it is vacuous — the disagree-mutation would change nothing. Here served ("tt-served") ≠ requested
 * ("tt-req"), so a mutation that attributes any artifact to the requested model makes the four disagree.
 *
 * <p><b>Q2 is the centerpiece: ONE cross-artifact consistency assertion</b> — body, span, ledger, cost
 * metric all say the SAME served model. Mutation ({@code recordGoldenSpend}: {@code response.model()} →
 * {@code request.model()}) attributes the cost metric to the REQUESTED model → the four disagree → red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Priced so the cost metric emits ($1/1k → the served model carries a real spend).
        "pointsman.pricing.models.tt-served.input-per-1k=1.0",
        "pointsman.pricing.models.tt-served.output-per-1k=1.0",
})
@ActiveProfiles("test")
@WithOtelTracing
class TraceTruthTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    private static final String REQUESTED = "tt-req";     // A — named, fails
    private static final String SERVED = "tt-served";     // B — family sibling, answers

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;
    @Autowired ModelRegistry modelRegistry;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired IdentityAdminService admin;
    @Autowired UsageEventRepository usageEvents;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        usageEvents.deleteAll();
        // Default openai echo (serves whatever model the body names, via templating).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"{{jsonPath request.body '$.model'}}",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}""")));
    }

    @Test
    void theFallbackTraceAndAllFourArtifactsAgreeOnTheModelThatAnswered() {
        RegistryFixture.registry()
                .model(REQUESTED).family("fam-x").tier("mid")
                .model(SERVED).family("fam-x").tier("mid").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key(REQUESTED, SERVED).issue(admin);
        // tt-req 500s on openai → the ladder hops to the family sibling tt-served (rung 2).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(REQUESTED)))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"down\"}}")));

        ResponseEntity<String> res = chat(key, REQUESTED);
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));

        // ── Q1 — the trace shows BOTH attempts; the serving one names the model that ANSWERED ──
        List<SpanData> attempts = spans.stream().filter(s -> s.getName().equals("provider.attempt"))
                .sorted(Comparator.comparing(SpanData::getStartEpochNanos)).toList();
        assertThat(attempts).as("both fallback attempts appear").hasSize(2);
        SpanData failed = attempts.get(0);
        SpanData serving = attempts.get(1);
        assertThat(failed.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(str(failed, "pointsman.arm")).isEqualTo("openai:" + REQUESTED);
        assertThat(str(serving, "pointsman.served")).isEqualTo("true");
        assertThat(str(serving, "pointsman.arm"))
                .as("the serving span names the model that ANSWERED (B), not the requested (A)")
                .isEqualTo("openai:" + SERVED);
        // no orphan — both attempts share the request's trace (the O-3 continuity contract, here on fallback)
        String serverTraceId = spans.stream().filter(s -> s.getName().startsWith("http post /v1"))
                .findFirst().orElseThrow().getTraceId();
        assertThat(java.util.stream.Stream.of(failed.getTraceId(), serving.getTraceId(), serverTraceId)
                .distinct().count()).as("no orphaned attempt span — one trace").isEqualTo(1L);

        // ── Q2 (CENTERPIECE) — the four served-model artifacts must AGREE on the model that answered ──
        String bodyModel = jsonField(res.getBody(), "model");
        String spanServedModel = servingProviderSpan(spans);
        String ledgerModel = servedLedgerRow().getModel();
        String costMetricModel = costMetricModelTag();

        assertThat(java.util.stream.Stream.of(bodyModel, spanServedModel, ledgerModel, costMetricModel)
                .distinct().count())
                .as("CROSS-ARTIFACT CONSISTENCY — response body, provider span, usage ledger, and cost "
                        + "metric must all name the SAME served model. Body=%s span=%s ledger=%s metric=%s",
                        bodyModel, spanServedModel, ledgerModel, costMetricModel)
                .isEqualTo(1L);
        assertThat(bodyModel)
                .as("...and that agreed model is the one that ANSWERED (B), not the requested (A)")
                .isEqualTo(SERVED);
    }

    // ── the four artifacts, each read from its real source ─────────────────────

    /** (b) the SERVED model on the trace — gen_ai.response.model on the non-errored provider span. */
    private String servingProviderSpan(List<SpanData> spans) {
        return spans.stream()
                .filter(s -> str(s, "gen_ai.operation.name") != null)
                .filter(s -> s.getStatus().getStatusCode() != StatusCode.ERROR)
                .map(s -> str(s, "gen_ai.response.model"))
                .filter(m -> m != null && !m.isBlank())
                .findFirst().orElseThrow(() -> new AssertionError("no serving provider span with response.model"));
    }

    /** (c) the ledger row (async) — awaited, then the served-model row. */
    private UsageEvent servedLedgerRow() {
        await().atMost(Duration.ofSeconds(5)).until(() -> !usageEvents.findAll().isEmpty());
        return usageEvents.findAll().stream()
                .max(Comparator.comparing(UsageEvent::getId))
                .orElseThrow(() -> new AssertionError("no usage_events row written"));
    }

    /** (d) the cost metric's model tag — the single gateway.request.cost.usd counter this request emitted. */
    private String costMetricModelTag() {
        io.micrometer.core.instrument.Counter c = meters.find("gateway.request.cost.usd").counter();
        assertThat(c).as("gateway.request.cost.usd was emitted").isNotNull();
        return c.getId().getTag("model");
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", "trace truth"))), headers),
                String.class);
    }

    private static String jsonField(String body, String field) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).path(field).asText();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
