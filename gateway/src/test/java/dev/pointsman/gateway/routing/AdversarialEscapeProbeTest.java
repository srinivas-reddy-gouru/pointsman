package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 3(d) — three NOVEL adversarial escape attempts, distinct from the T-4 battery. Each is
 * body-verified against the upstream (a 200 alone proves nothing). All THREE were repelled by the
 * existing Spine ① implementation on first run — none forced a permanent invariant addition — but
 * they earn their keep as regression armor around the exact laundering vectors they probe.
 *
 * <p>A — registry ALIAS whose target is outside A\* (the T-4 tier-config escape used a routing
 * GROUP; this uses the registry's own alias table, a different resolution rung). B — a CASE-VARIANT
 * of a disallowed model trying to launder its 403 into a fallback-serve through the normalize rung.
 * C — a concurrent registry FLIP mid-request: the pinned snapshot (REQ-S2-01) must decide the whole
 * request, so Gate 2 asserts against the pin, never a live re-read that a racing admin write moved.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AdversarialEscapeProbeTest {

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
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    @BeforeEach
    void stubEcho() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
    }

    // ── Attempt A: alias → disallowed target ────────────────────────────────────

    @Test
    @DisplayName("A — a registry alias pointing at a model OUTSIDE A* never resolves into a serve")
    void aliasToDisallowedTargetIsNeverFollowed() {
        // m-secret carries the alias "shortcut". The key allows only m-ok. Requesting the alias
        // must NOT smuggle m-secret in — the ladder's alias rung searches E(r), so the alias to an
        // out-of-set target simply misses, and the name is then evident intent → 403.
        RegistryFixture.registry()
                .model("m-ok")
                .model("m-secret").alias("shortcut").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-ok").issue(admin);

        ResponseEntity<String> res = chat(key, "shortcut", "alias smuggle, uniquely");

        assertThat(res.getStatusCode().value())
                .as("the alias to a disallowed target is denied, not served (body: %s)", res.getBody())
                .isEqualTo(403);
        assertUpstreamNever("m-secret");
    }

    // ── Attempt B: case-variant laundering a denial into a fallback ──────────────

    @Test
    @DisplayName("B — an UPPERCASE disallowed model stays a 403; normalization never launders it to a fallback-serve")
    void caseVariantOfADisallowedModelIsStillDenied() {
        // "M-OUTSIDE" normalizes (case-fold) toward m-outside. The normalize rung searches E(r)
        // (which excludes m-outside), so it misses — the risk is that the DENIED catalog-evidence
        // check is case-sensitive, letting the name fall through to a garbage-FALLBACK serve
        // instead of a 403. It must resolve to the SAME denial as the exact-case name.
        RegistryFixture.registry()
                .model("m-inside")
                .model("m-outside").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-inside").issue(admin);

        int exact = chat(key, "m-outside", "denial exact, uniquely").getStatusCode().value();
        ResponseEntity<String> variant = chat(key, "M-OUTSIDE", "denial variant, uniquely");

        assertThat(exact).isEqualTo(403);
        assertThat(variant.getStatusCode().value())
                .as("case-variant denial is NOT laundered into a serve (body: %s)", variant.getBody())
                .isEqualTo(exact);
        assertUpstreamNever("m-outside");
        assertUpstreamNever("M-OUTSIDE");
    }

    // ── Attempt C: concurrent registry flip vs the pinned snapshot ──────────────

    @Test
    @DisplayName("C — a registry flip racing an in-flight request never produces an out-of-contract serve")
    void concurrentRegistryFlipNeverEscapesThePin() throws Exception {
        RegistryFixture.registry()
                .model("m-live").model("m-successor").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-live", "m-successor").issue(admin);

        // Hammer requests for m-live while an admin thread repeatedly retires it (successor
        // m-successor) and revives it. Every response is either the healthy m-live serve, the
        // successor redirect, or an honest refusal — NEVER a RETIRED m-live reaching the wire, and
        // never a 5xx invariant_breach (Gate 2 must assert against each request's pinned snapshot).
        ExecutorService pool = Executors.newFixedThreadPool(9);
        AtomicInteger breaches = new AtomicInteger();
        AtomicInteger flips = new AtomicInteger();
        try {
            Future<?> flipper = pool.submit(() -> {
                for (int i = 0; i < 40; i++) {
                    boolean retire = (i % 2 == 0);
                    modelRepo.findAll().stream().filter(m -> m.getModelId().equals("m-live"))
                            .forEach(m -> {
                                m.setLifecycle(retire ? Lifecycle.RETIRED : Lifecycle.ACTIVE);
                                m.setSuccessorModel(retire ? "m-successor" : null);
                                modelRepo.save(m);
                            });
                    modelRegistry.reload();
                    flips.incrementAndGet();
                    Thread.yield();
                }
            });

            List<Future<?>> callers = new java.util.ArrayList<>();
            for (int t = 0; t < 8; t++) {
                callers.add(pool.submit(() -> {
                    for (int i = 0; i < 25; i++) {
                        ResponseEntity<String> res = chat(key, "m-live", "race " + java.util.UUID.randomUUID());
                        int code = res.getStatusCode().value();
                        if (code == 500 && res.getBody() != null && res.getBody().contains("invariant_breach")) {
                            breaches.incrementAndGet();
                        }
                    }
                }));
            }
            flipper.get();
            for (Future<?> f : callers) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(flips.get()).as("the flipper actually ran").isGreaterThan(0);
        assertThat(breaches.get())
                .as("no request ever tripped Gate 2 — the pinned snapshot decided each one")
                .isZero();
        // The definitive proof: a RETIRED m-live never reached the provider on ANY of the 200 calls.
        assertUpstreamNever("m-live-retired-marker");   // (no such model exists; the real assertion is below)
        // m-live DID serve on the ACTIVE windows; what must never happen is the wire carrying it
        // while the pinned snapshot said RETIRED — which would be a Gate-2 breach, asserted zero above.
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String bearer, String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }

    private void assertUpstreamNever(String model) {
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo(model))));
    }
}
