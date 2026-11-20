package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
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
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * O-1's three legibility proofs, end-to-end on real HTTP + the in-memory span capture:
 *
 * <ol>
 *   <li><b>G-C / plan Q1</b> — a forced A→B fallback shows BOTH attempts as their own spans: the failed
 *       one status=error with its arm, the serving one with {@code pointsman.served=true} and arm B. Before
 *       O-1 the trace had only the provider spans — no gateway-owned attempt story.</li>
 *   <li><b>G-A, the DENIED case</b> — a 403 is legible in the trace: the {@code resolve} span is
 *       status=error with {@code pointsman.resolution.reason=denied} and the requested model.</li>
 *   <li><b>G-2 ruling</b> — a guardrail dependency failure fails OPEN and emits
 *       {@code guardrail.degraded} (which rule, why) on the guardrail span.</li>
 * </ol>
 *
 * <p>Mutations (flip-to-red): collapse the attempt spans ({@code begin("attempt")} → the disabled
 * handle) → (1) reddens; drop the {@code denied} reason tag in the resolver switch → (2) reddens;
 * remove the {@code guardrail.degraded} emission → (3) reddens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Two DEPLOYMENTS of one model (rung 1): openai (primary, will fail) + anthropic (serves).
        "pointsman.routing.groups.m-dual.strategy=priority",
        "pointsman.routing.groups.m-dual.candidates[0].provider=openai",
        "pointsman.routing.groups.m-dual.candidates[0].model=m-dual",
        "pointsman.routing.groups.m-dual.candidates[0].weight=2",
        "pointsman.routing.groups.m-dual.candidates[1].provider=anthropic",
        "pointsman.routing.groups.m-dual.candidates[1].model=m-dual",
        "pointsman.routing.groups.m-dual.candidates[1].weight=1",
})
@ActiveProfiles("test")
@WithOtelTracing
class ObservabilityO1SpanTest {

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

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    /** A guardrail whose dependency is "down": inspect always throws → the G-2 fail-open path. */
    @TestConfiguration
    static class ThrowingGuardrailConfig {
        @Bean
        Guardrail alwaysThrowingGuardrail() {
            return new Guardrail() {
                @Override public String name() { return "o1-degraded-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                // GR-1 (Ruling R): MONITOR explicitly — this probe's purpose is the DEGRADED EVENT
                // with traffic unbroken, which post-Ruling-R is the monitor fail-open case (the
                // default ENFORCE now fails closed and 503s every request in this context — it did,
                // deterministically, when GR-1 landed: this probe was a second pin of the retired
                // blanket fail-open).
                @Override public GuardrailMode mode() { return GuardrailMode.MONITOR; }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    throw new IllegalStateException("dependency down (test probe)");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"m","type":"message","role":"assistant","model":"m-dual",
                         "content":[{"type":"text","text":"x"}],
                         "stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}""")));
    }

    // ── 1. G-C / Q1: a fallback trace shows BOTH attempts ─────────────────────

    @Test
    void fallbackTraceShowsTheFailedAndTheServingAttemptAsSeparateSpans() {
        RegistryFixture.registry().model("m-dual").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual").issue(admin);
        // openai (primary arm) 500s for m-dual → the ladder hops → anthropic serves it.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-dual")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"boom\"}}")));

        ResponseEntity<String> res = chat(key, "m-dual");
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));
        List<SpanData> attempts = spans.stream()
                .filter(s -> s.getName().equals("provider.attempt"))
                .sorted(Comparator.comparing(SpanData::getStartEpochNanos))
                .toList();

        assertThat(attempts).as("both ladder attempts appear as their own spans").hasSize(2);
        SpanData failed = attempts.get(0);
        SpanData serving = attempts.get(1);
        assertThat(str(failed, "pointsman.arm")).isEqualTo("openai:m-dual");
        assertThat(failed.getStatus().getStatusCode())
                .as("the failed attempt is status=error").isEqualTo(StatusCode.ERROR);
        assertThat(failed.getEvents().stream().map(e -> e.getName()))
                .as("the hop is an event on the failing attempt").contains("fallback.hop");
        assertThat(str(failed, "pointsman.fallback.to")).isEqualTo("anthropic:m-dual");
        assertThat(str(serving, "pointsman.arm"))
                .as("the serving attempt carries arm B (the served-model fact)").isEqualTo("anthropic:m-dual");
        assertThat(str(serving, "pointsman.served")).isEqualTo("true");
        assertThat(serving.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
    }

    // ── 2. G-A: the DENIED 403 is legible in the trace ────────────────────────

    @Test
    void deniedRequestErrorMarksTheResolveSpanWithTheReason() {
        RegistryFixture.registry().model("m-allowed").model("m-secret").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-allowed").issue(admin);   // m-secret NOT allowed

        ResponseEntity<String> res = chat(key, "m-secret");
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(403);

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().equals("model.resolve"), Duration.ofSeconds(5));
        SpanData resolve = spans.stream().filter(s -> s.getName().equals("model.resolve"))
                .findFirst().orElseThrow();
        assertThat(resolve.getStatus().getStatusCode())
                .as("a DENIED resolution error-marks the resolve span").isEqualTo(StatusCode.ERROR);
        assertThat(str(resolve, "pointsman.resolution.reason")).isEqualTo("denied");
        assertThat(str(resolve, "gen_ai.request.model")).isEqualTo("m-secret");
    }

    // ── 3. G-2: guardrail dependency down → fail-open + the degraded event ────

    @Test
    void guardrailFailOpenEmitsTheDegradedEventOnTheGuardrailSpan() {
        RegistryFixture.registry().model("m-dual").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual").issue(admin);

        ResponseEntity<String> res = chat(key, "m-dual");
        assertThat(res.getStatusCode().value())
                .as("fail-OPEN: the throwing guardrail must not break traffic; body: %s", res.getBody())
                .isEqualTo(200);

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().equals("guardrail.input"), Duration.ofSeconds(5));
        SpanData guardrail = spans.stream().filter(s -> s.getName().equals("guardrail.input"))
                .findFirst().orElseThrow();
        assertThat(guardrail.getEvents().stream().map(e -> e.getName()))
                .as("the degradation is visible on the guardrail span").contains("guardrail.degraded");
        assertThat(str(guardrail, "pointsman.guardrail.degraded.rule")).isEqualTo("o1-degraded-probe");
        assertThat(str(guardrail, "pointsman.guardrail.degraded.why")).isEqualTo("IllegalStateException");
        assertThat(str(guardrail, "pointsman.guardrail.degraded.failed"))
                .as("GR-1: the degraded event says WHICH WAY it failed — monitor fails open").isEqualTo("open");
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "o1 spans " + UUID.randomUUID()))), headers), String.class);
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
