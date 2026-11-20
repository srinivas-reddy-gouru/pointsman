package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * O-5 — the golden-signal metrics + the metric→trace exemplar click-through, proven end-to-end. Only the
 * genuinely-missing signals are asserted here; the RED basics (rate/errors) ride Boot's
 * {@code http.server.requests} and token usage rides Spring AI's {@code gen_ai.client.token.usage} — O-5
 * does NOT duplicate those (Phase-0 finding). Every label is on the {@code CardinalityGateTest}
 * allow-list; that gate (a separate suite member) walks these meters and proves no unbounded label.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.prometheus.metrics.export.enabled=true",
        "management.metrics.distribution.percentiles-histogram.http.server.requests=true",
        "management.metrics.distribution.percentiles-histogram.gateway.stream.ttft=true",
        // Priced so the cost signal is > 0 ($1/1k in+out → a 14-token reply costs $0.014).
        "pointsman.pricing.models.gpt-4o-mini.input-per-1k=1.0",
        "pointsman.pricing.models.gpt-4o-mini.output-per-1k=1.0",
        "pointsman.pricing.models.m-dual.input-per-1k=1.0",
        "pointsman.pricing.models.m-dual.output-per-1k=1.0",
        // A two-deployment group for the fallback rung-depth signal (openai fails → anthropic serves).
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
@WithSemanticCache
class GoldenMetricsTest {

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
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;
    @Autowired ModelRegistry modelRegistry;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired IdentityAdminService admin;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    /** An identified caller — anonymous traffic no longer caches (C-1 per-caller salt), so the
     *  cost-saved (cache-hit) signal needs a stable key. */
    private String rawKey;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        String orgName = "Golden Metrics IT " + System.nanoTime();
        dev.pointsman.gateway.identity.Organization org =
                admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        rawKey = admin.issueKey(new IdentityAdminService.KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
        stubOpenAiEcho();
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"m","type":"message","role":"assistant","model":"m-dual",
                         "content":[{"type":"text","text":"x"}],
                         "stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":4}}""")));
    }

    private void stubOpenAiEcho() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"{{jsonPath request.body '$.model'}}",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}""")));
    }

    @Test
    void aServedRequestRecordsCostByModelAndProvider() {
        chat("gpt-4o-mini", "golden cost " + UUID.randomUUID(), false);

        io.micrometer.core.instrument.Counter cost = meters.find("gateway.request.cost.usd")
                .tag("model", "gpt-4o-mini").tag("provider", "openai").counter();
        assertThat(cost).as("cost counter emitted with bounded model+provider labels").isNotNull();
        assertThat(cost.count()).as("the $ spend was summed").isGreaterThan(0.0);
    }

    @Test
    void aCacheHitRecordsTheAvoidedCostAsCostSaved() {
        String prompt = "identical golden prompt " + UUID.randomUUID();
        chat("gpt-4o-mini", prompt, false);   // MISS — populates cache + records cost
        ResponseEntity<String> hit = chat("gpt-4o-mini", prompt, false);   // HIT
        assertThat(hit.getHeaders().getFirst("X-Cache")).startsWith("HIT");

        io.micrometer.core.instrument.Counter saved = meters.find("gateway.cache.cost_saved.usd")
                .tag("model", "gpt-4o-mini").counter();
        assertThat(saved).as("cost_saved counter emitted with a bounded model label").isNotNull();
        assertThat(saved.count()).as("the avoided provider spend was summed").isGreaterThan(0.0);
    }

    @Test
    void aStreamRecordsTheTtftHistogram() {
        // Streaming needs an actual SSE response from the provider (the JSON echo doesn't stream).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"},"
                        + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")));
        chat("gpt-4o-mini", "golden ttft " + UUID.randomUUID(), true);

        io.micrometer.core.instrument.Timer ttft = meters.find("gateway.stream.ttft").timer();
        assertThat(ttft).as("ttft timer emitted").isNotNull();
        assertThat(ttft.count()).as("the streaming first-token latency was recorded").isGreaterThan(0L);
    }

    @Test
    void aFallbackRecordsTheRungDepthDistribution() {
        RegistryFixture.registry().model("m-dual").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual").issue(admin);
        // openai 500s m-dual → the ladder hops to anthropic (rung 2).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-dual")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"boom\"}}")));

        ResponseEntity<String> res = chatKeyed(key, "m-dual", "golden fallback " + UUID.randomUUID());
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);

        io.micrometer.core.instrument.DistributionSummary depth =
                meters.find("gateway.fallback.rung_depth").summary();
        assertThat(depth).as("rung_depth summary emitted").isNotNull();
        assertThat(depth.max()).as("a fallback reached rung 2 (openai→anthropic)").isGreaterThanOrEqualTo(2.0);
    }

    @Test
    void theHttpLatencyHistogramHasBucketsAndExemplarsCarryATraceId() {
        chat("gpt-4o-mini", "golden exemplar " + UUID.randomUUID(), false);

        PrometheusMeterRegistry prom = prometheus();
        String om = prom.scrape("application/openmetrics-text");

        // RED "duration" is a real histogram now (buckets), not a plain timer.
        assertThat(om).as("http.server.requests publishes histogram buckets")
                .contains("http_server_requests_seconds_bucket");

        // The metric→trace click-through: at least one sample carries an exemplar with a trace_id.
        // Asserted as PRESENT, not mutated off — the negative is NOT cleanly expressible in this stack:
        // Boot wires the exemplar bridge robustly (a Tracer + span context persist even with
        // @WithOtelTracing omitted AND management.tracing.enabled=false — verified during the build), so
        // "force the bridge off" would require excluding Boot autoconfigs, out of scope for an obs phase.
        // The causal claim still holds by construction: an exemplar IS a captured span context — absent a
        // current span it cannot be sampled.
        assertThat(om.lines().anyMatch(l -> l.contains("trace_id=")))
                .as("an OpenMetrics sample carries a trace_id exemplar (the metric→trace link)")
                .isTrue();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private PrometheusMeterRegistry prometheus() {
        if (meters instanceof PrometheusMeterRegistry p) {
            return p;
        }
        if (meters instanceof io.micrometer.core.instrument.composite.CompositeMeterRegistry c) {
            return c.getRegistries().stream()
                    .filter(r -> r instanceof PrometheusMeterRegistry)
                    .map(r -> (PrometheusMeterRegistry) r).findFirst().orElseThrow();
        }
        throw new AssertionError("no PrometheusMeterRegistry: " + meters.getClass());
    }

    private ResponseEntity<String> chat(String model, String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);   // identified → cacheable (C-1)
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", content)),
                        "stream", stream), headers), String.class);
    }

    private ResponseEntity<String> chatKeyed(String bearer, String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }

    /**
     * The per-stage timer, end to end. The unit fixture proves the mechanism records; this proves
     * the SEAMS ARE WHERE THEY SAY THEY ARE - a real served request has to move resolve, the rate
     * limit reservation and the ledger handoff, the last two of which had no seam at all and were
     * time inside the dispatch bucket that no number accounted for.
     */
    /** The soak's stability gate reads these three names from /actuator/prometheus and refuses a run in which one is
     *  absent from every scrape - which is what a clean run produced while they were created on first increment. */
    @Test
    void theAccountingFailureCountersAreExportedAtZeroBeforeAnyFailure() {
        String scrape = prometheus().scrape();
        assertThat(scrape).containsPattern("(?m)^gateway_stream_settlement_failures_total(\\{[^}]*\\})? 0\\.0$");
        // cqb2-g4drv (7 Oct 2026): an upstream cancel that threw and was contained so the settlement still ran.
        assertThat(scrape).containsPattern("(?m)^gateway_stream_cancel_contained_total(\\{[^}]*\\})? 0\\.0$");
        assertThat(scrape).containsPattern("(?m)^gateway_usage_journal_replay_failures_total(\\{[^}]*\\})? 0\\.0$");
        assertThat(scrape).containsPattern("(?m)^pointsman_limits_engine_errors_total\\{[^}]*stage=\"reconcile\"[^}]*\\} 0\\.0$");
    }

    @Test
    void aServedRequestPricesEveryStageItPassesThrough() {
        chat("gpt-4o-mini", "golden stage " + UUID.randomUUID(), false);

        for (String stage : List.of("model.resolve", "ratelimit.reserve", "ledger.write")) {
            io.micrometer.core.instrument.Timer timer =
                    meters.find("gateway.stage").tag("stage", stage).timer();
            assertThat(timer).as("no timer for stage %s: the seam is missing or misnamed", stage)
                    .isNotNull();
            assertThat(timer.count()).as("stage %s recorded no sample", stage).isGreaterThan(0L);
        }
    }
}
