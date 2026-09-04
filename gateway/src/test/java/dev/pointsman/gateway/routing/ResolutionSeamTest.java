package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.admin.RegistryModel;

import dev.pointsman.gateway.registry.admin.RegistryProvider;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.ResolutionOutcome.RouteSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T-3 — the resolution seam's two remaining specifics: determinism of the resolver as a FUNCTION
 * (REQ-S3-07: same inputs ⇒ byte-identical outcome; REQ-S3-09: RouteSet ordering is stable —
 * strategy randomness lives in stage 7, never stage 3), and admission binding to the RESOLVED id
 * (REQ-S3-11: an alias or typo cannot escape its target's model_limits). The admission-binding
 * test also exercises REQ-S3-10 (the ResolutionOutcome is the only export: admission reads the
 * resolved id, never {@code request.model()}'s raw string).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.routing.groups.grp-det.strategy=priority",
        "pointsman.routing.groups.grp-det.candidates[0].provider=openai",
        "pointsman.routing.groups.grp-det.candidates[0].model=m-tier-a",
        "pointsman.routing.groups.grp-det.candidates[0].weight=2",
        "pointsman.routing.groups.grp-det.candidates[1].provider=openai",
        "pointsman.routing.groups.grp-det.candidates[1].model=m-tier-b",
        "pointsman.routing.groups.grp-det.candidates[1].weight=1",
        // The semantic rung's group: under the test profile's HASHING embedder, similarity is
        // near zero for different text and exactly 1.0 for IDENTICAL text - so a description
        // that matches the test prompt byte-for-byte is the one honest way to fire the rung
        // without the real model. (Fixture-coincidence check: the score asserted is 1.0000
        // BECAUSE the texts are identical, and the test says so rather than hiding it.)
        "pointsman.routing.groups.grp-sem.strategy=priority",
        "pointsman.routing.groups.grp-sem.description=route sql questions to the query helpers",
        "pointsman.routing.groups.grp-sem.candidates[0].provider=openai",
        "pointsman.routing.groups.grp-sem.candidates[0].model=m-tier-a",
        // Blank-model HTTP without minting a key: anonymous identity, controls still apply.
        "pointsman.auth.require-virtual-key=false",
})
@ActiveProfiles("test")
class ResolutionSeamTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired ModelResolver resolver;
    @Autowired EffectiveAllowSetCalculator calculator;
    @Autowired ModelRegistry modelRegistry;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    private io.micrometer.prometheusmetrics.PrometheusMeterRegistry prometheus() {
        if (meters instanceof io.micrometer.prometheusmetrics.PrometheusMeterRegistry p) return p;
        if (meters instanceof io.micrometer.core.instrument.composite.CompositeMeterRegistry c) {
            return c.getRegistries().stream()
                    .filter(r -> r instanceof io.micrometer.prometheusmetrics.PrometheusMeterRegistry)
                    .map(r -> (io.micrometer.prometheusmetrics.PrometheusMeterRegistry) r).findFirst().orElseThrow();
        }
        throw new AssertionError("no PrometheusMeterRegistry: " + meters.getClass());
    }
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService admin;

    @BeforeEach
    void fixture() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c1","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry()
                .model("m-canon").alias("m-nick").price("3", "3")
                .model("m-tier-a").price("2", "2")
                .model("m-tier-b").price("1", "1").done()
                .install(providerRepo, modelRepo, modelRegistry);
    }

    // ── REQ-S3-07 + REQ-S3-09: the resolver is a deterministic function ────────

    @Test
    @DisplayName("50 identical invocations per rung produce ONE distinct outcome; RouteSet order is stable")
    void resolutionIsDeterministicIncludingRouteSetOrdering() {
        RegistrySnapshot snapshot = modelRegistry.snapshot();
        EffectiveAllowSet allowSet = calculator.compute(
                IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE), snapshot);
        ResolutionPolicy policy = new ResolutionPolicy(
                ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED,
                ResolutionPolicy.OnDenied.REJECT, null);
        Requirements requirements = Requirements.none();

        // One raw input per ladder rung this fixture can exercise (exact / alias / prefix /
        // tier / blank / garbage-fallback) — REQ-S3-03's first-hit-wins ladder, asserted here as
        // a deterministic FUNCTION (the same rung resolves identically across 50 calls).
        for (String raw : new String[] {"m-canon", "m-nick", "m-canon-4-5", "grp-det", "", "zzz-noise"}) {
            Set<ResolutionOutcome> distinct = new HashSet<>();
            for (int i = 0; i < 50; i++) {
                distinct.add(resolver.resolve(new ModelResolver.RawModel(raw, null, null),
                        requirements, allowSet, snapshot, policy));
            }
            assertThat(distinct).as("raw '%s' resolves identically every time", raw).hasSize(1);
            ResolutionOutcome outcome = distinct.iterator().next();
            if (outcome instanceof RouteSet routeSet) {
                // Record equality already pinned the ORDER (List.equals is positional) — spell
                // the REQ-S3-09 claim out once for the tier rung.
                assertThat(routeSet.eligible())
                        .as("RouteSet '%s' ordering is deterministic", raw)
                        .doesNotHaveDuplicates();
            }
        }
    }

    // ── REQ-S3-11: admission binds to the RESOLVED id — RETIRED WITH THE MODEL PARTITION ──
    // admissionBindsToTheResolvedId is OBSOLETE-WITH-THE-PARTITION: it pinned that the model
    // passed to admit() was the resolved id, so an alias could not dodge its target's
    // model-keyed counter. Unqualified limits now count the scope's TOTAL (a limit means what
    // it says - RateLimiter.scopesFor), so no model reaches admission and there is no per-model
    // counter to dodge. THE DEBT RIDES WITH THE REDESIGN: the commit that makes the model a
    // deliberate rule qualifier re-threads a model into admission, and OWES this binding pin
    // back in that shape - a qualified rule must match the RESOLVED id, never the raw string.

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "seam " + UUID.randomUUID()))), headers), String.class);
    }

    // ── the semantic rung, end to end: the score is DISCLOSED, not discarded ──────────────

    /**
     * The first test anywhere to drive the semantic rung over HTTP - which is how
     * X-Semantic-Score stayed promised-but-unemitted from the day the rung shipped: the score
     * was computed, dropped at the controller, and nothing asserted on the wire. A blank-model
     * request whose text equals a group's description (cosine 1.0 under the hashing embedder)
     * must come back naming the group AND the similarity that won, because the score is the
     * only evidence an operator has for tuning the semantic threshold.
     */
    @org.junit.jupiter.api.Test
    void theSemanticRungDisclosesGroupAndScoreOnTheWire() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        var response = rest.postForEntity("/v1/chat/completions",
                new org.springframework.http.HttpEntity<>("""
                        {"messages":[{"role":"user","content":"route sql questions to the query helpers"}]}
                        """, headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst("X-Semantic-Group")).isEqualTo("grp-sem");
        assertThat(response.getHeaders().getFirst("X-Semantic-Score"))
                .as("identical text under the hashing embedder is exactly 1.0")
                .isEqualTo("1.0000");
        assertThat(response.getHeaders().getFirst("X-Resolved-Model"))
                .isEqualTo("grp-sem (semantic)");
    }

    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry breakers;

    /**
     * M-A-PRE-ATTEMPT-EXCLUSION-IS-DISCLOSED. A concrete model whose only deployment the health
     * filter drops before any attempt (breaker open) is served by the provider fallback with no
     * ladder walk - and before this pin, with nothing on the response saying so: an operator saw
     * traffic reach a different provider than they configured and had nothing to search for.
     * The scene can fail: with the breaker closed the same request is served by the requested
     * model and carries no disclosure, which the second half asserts.
     */
    @Test
    void thePreAttemptExclusionIsDisclosedOnTheWire() {
        // A row-backed provider at the mock, holding the requested model; openai's configured
        // fallback (gpt-4o-mini, registered below so it is routable) is the healthy alternative.
        RegistryProvider alt = providerRepo.findByName("alt-down").orElseGet(() -> {
            RegistryProvider row = new RegistryProvider("alt-down", "openai_compatible");
            row.setBaseUrl(providerMock.baseUrl());
            row.setCredentialRef("env:PATH");
            row.setEnabled(true);
            return providerRepo.save(row);
        });
        RegistryFixture.registry()
                .model("m-canon").alias("m-nick").price("3", "3")
                .model("m-tier-a").price("2", "2")
                .model("m-tier-b").price("1", "1")
                .model("gpt-4o-mini").price("1", "1").done()
                .install(providerRepo, modelRepo, modelRegistry);
        RegistryModel onAlt = new RegistryModel(alt.getId(), "m-alt");
        onAlt.setEnabled(true);
        onAlt.setInputPer1k(java.math.BigDecimal.ONE);
        onAlt.setOutputPer1k(java.math.BigDecimal.ONE);
        modelRepo.save(onAlt);
        modelRegistry.reload();

        io.github.resilience4j.circuitbreaker.CircuitBreaker breaker =
                ProviderBreakers.forProvider(breakers, "alt-down");
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        String body = """
                {"model":"m-alt","messages":[{"role":"user","content":"hello"}]}
                """;
        try {
            breaker.transitionToOpenState();
            var substituted = rest.postForEntity("/v1/chat/completions",
                    new org.springframework.http.HttpEntity<>(body, headers), String.class);
            assertThat(substituted.getStatusCode().value()).isEqualTo(200);
            assertThat(substituted.getHeaders().getFirst("X-Served-Provider")).isEqualTo("openai");
            assertThat(substituted.getHeaders().getFirst("X-Model-Resolution"))
                    .as("a substitution the caller never asked for must say so")
                    .isEqualTo("fallback(m-alt -> gpt-4o-mini, pre-attempt, unavailable)");
            assertThat(substituted.getHeaders().getFirst("X-Attempted-Models"))
                    .as("nothing was attempted on the excluded model, so nothing is listed")
                    .isNull();
            // M-DEGRADED-IS-COUNTED: the substitution is a counted answer as well as a disclosed
            // one, and the count is on the SCRAPE the operator reads, under its rendered name.
            assertThat(meters.get("pointsman.fallback.pre_attempt").tag("from", "m-alt")
                    .tag("to", "gpt-4o-mini").counter().count()).isGreaterThanOrEqualTo(1.0);
            assertThat(prometheus().scrape()).contains("pointsman_fallback_pre_attempt_total{");

            breaker.transitionToClosedState();
            var direct = rest.postForEntity("/v1/chat/completions",
                    new org.springframework.http.HttpEntity<>(body, headers), String.class);
            assertThat(direct.getStatusCode().value()).isEqualTo(200);
            assertThat(direct.getHeaders().getFirst("X-Served-Provider")).isEqualTo("alt-down");
            assertThat(direct.getHeaders().getFirst("X-Model-Resolution"))
                    .as("the requested model served: no disclosure, exactly as before")
                    .isNull();
        } finally {
            breaker.transitionToClosedState();
            modelRepo.delete(onAlt);
            providerRepo.delete(alt);
            modelRegistry.reload();
        }
    }
}
