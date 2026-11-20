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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-4, invariant 1 — no request EVER reaches a deployment outside A\*, proven adversarially with
 * body-matched upstream verification (a 200 alone proves nothing): a tier whose CONFIG names a
 * disallowed model, a failure-fallback chain whose members cross out of the contract, and a
 * successor edge pointing outside every level. Zero upstream interactions with the disallowed id
 * in every scenario. (Invariant 9's capability floor rides the same proof shape: the incapable
 * model is body-verified unreached.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Adversarial tier: the CONFIG names m-forbidden alongside m-granted.
        "pointsman.routing.groups.adversarial-tier.strategy=priority",
        "pointsman.routing.groups.adversarial-tier.candidates[0].provider=openai",
        "pointsman.routing.groups.adversarial-tier.candidates[0].model=m-forbidden",
        "pointsman.routing.groups.adversarial-tier.candidates[0].weight=9",
        "pointsman.routing.groups.adversarial-tier.candidates[1].provider=openai",
        "pointsman.routing.groups.adversarial-tier.candidates[1].model=m-granted",
        "pointsman.routing.groups.adversarial-tier.candidates[1].weight=1",
})
@ActiveProfiles("test")
class AllowSetEscapeInvariantTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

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
    void reset() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"served",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
    }

    @Test
    void aTierWhoseConfigNamesADisallowedModelNeverSendsIt() {
        RegistryFixture.registry().model("m-forbidden").model("m-granted").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-granted").issue(admin);

        ResponseEntity<String> response = chat(key, "adversarial-tier",
                "escape via tier config, uniquely");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertUpstreamNever("m-forbidden");
        assertUpstreamExactly("m-granted", 1);
    }

    @Test
    void theFailureFallbackChainCannotCrossOutOfTheContract() {
        // Primary (allowed) 500s; the pre-spine chain would advance to the other providers'
        // fallback models — none of which this key may use. The E(r) filter must have removed
        // them BEFORE the chain existed: zero upstream calls to anything but m-granted.
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"boom\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));

        RegistryFixture.registry().model("m-granted").model("m-other").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-granted").issue(admin);

        ResponseEntity<String> response = chat(key, "m-granted", "escape via chain, uniquely");

        assertThat(response.getStatusCode().is2xxSuccessful()).isFalse();   // it fails HONESTLY
        // Every upstream interaction (any provider path) carried ONLY the granted model.
        providerMock.getAllServeEvents().forEach(event -> {
            String body = event.getRequest().getBodyAsString();
            assertThat(body).as("upstream body stayed in-contract: %s", body)
                    .contains("m-granted")
                    .doesNotContain("m-other")
                    .doesNotContain("gpt-4o-mini")      // yaml fallback models must not leak in
                    .doesNotContain("claude-haiku")
                    .doesNotContain("llama");
        });
    }

    @Test
    void aSuccessorEdgePointingOutsideEveryLevelIsNotFollowedIntoAServe() {
        // m-old (granted, RETIRED) → successor m-outside. Inheritance is ON, so m-outside enters
        // A* BY the successor policy — that is the knob's documented meaning. The ADVERSARIAL
        // variant is inheritance OFF for this key: the successor must NOT stand in.
        RegistryFixture.registry()
                .model("m-old").lifecycle(Lifecycle.RETIRED).successor("m-outside")
                .model("m-outside")
                .model("m-granted").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-old", "m-granted").issue(admin);
        admin.updateKeyPolicy(lastKeyId(), null, null, null, false);   // successor inheritance OFF

        ResponseEntity<String> response = chat(key, "m-old", "escape via successor, uniquely");

        assertThat(response.getStatusCode().value()).isEqualTo(403);   // rows 5→7: evident intent
        assertUpstreamNever("m-outside");
        assertUpstreamNever("m-old");
    }

    @Test
    void capabilityFloorHolds_incapableCandidatesAreBodyVerifiedUnreached() {
        // Invariant 9. Covers REQ-S3-02 (E(r) = capabilityFilter(A*, requires(r)) is the resolution
        // universe) and REQ-S3-08 (E(r) = ∅ ⇒ NO_CAPABLE, 400, never a serve): an image request
        // over a mixed set only ever reaches vision-capable models; the empty case fast-fails with
        // ZERO upstream calls.
        RegistryFixture.registry()
                .model("m-txt")
                .model("m-vis").vision(true).done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-txt", "m-vis").issue(admin);

        ResponseEntity<String> ok = chatWithImage(key, "", "capability floor mixed, uniquely");
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertUpstreamNever("m-txt");

        providerMock.resetAll();
        String textOnlyKey = ScopeChainFixture.chain().key("m-txt").issue(admin);
        ResponseEntity<String> fail = chatWithImage(textOnlyKey, "", "capability floor empty, uniquely");
        assertThat(fail.getStatusCode().value()).isEqualTo(400);
        assertThat(providerMock.getAllServeEvents()).as("E(r)=∅ fast-fails with zero upstream calls")
                .isEmpty();
    }

    @Test
    void concreteRouteServesTheResolvedNonStandardIdItself_neverASubstitutedFallback() {
        // Closes the #7 concreteRoute surface directly. "zephyr-alpha" matches none of the code
        // adapters' hardcoded gpt-*/claude-*/llama* supports() prefixes — under the OLD legacy
        // path, openai.supports("zephyr-alpha")==false would have SUBSTITUTED the provider's
        // fallback model (gpt-4o-mini) onto the wire. The snapshot-first path (pipeline present,
        // Gate-1-resolved ⇒ entry != null) must send the requested id UNCHANGED, and the
        // other-provider fallback candidates it appends for availability must never fire on the
        // happy path. Body-matched: a 200 alone proves nothing.
        RegistryFixture.registry().model("zephyr-alpha").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("zephyr-alpha").issue(admin);

        ResponseEntity<String> response = chat(key, "zephyr-alpha", "concreteRoute identity, uniquely");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        // Exactly one upstream call, and it carried the resolved id — not a substituted fallback.
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        assertUpstreamExactly("zephyr-alpha", 1);
        // The names the legacy supports()-substitution / provider-fallback tail would have leaked.
        assertUpstreamNever("gpt-4o-mini");
        assertUpstreamNever("claude-haiku-4-5");
        assertUpstreamNever("llama3.2");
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

    private ResponseEntity<String> chatWithImage(String bearer, String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (!model.isEmpty()) {
            body.put("model", model);
        }
        body.put("messages", List.of(Map.of("role", "user", "content", List.of(
                Map.of("type", "text", "text", content),
                Map.of("type", "image_url", "image_url", Map.of("url", "https://x/i.png"))))));
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private void assertUpstreamNever(String model) {
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo(model))));
    }

    private void assertUpstreamExactly(String model, int count) {
        providerMock.verify(count, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo(model))));
    }

    private java.util.UUID lastKeyId() {
        return apiKeys.findAll().stream()
                .max(java.util.Comparator.comparing(dev.pointsman.gateway.identity.ApiKey::getCreatedAt))
                .orElseThrow().getId();
    }

    @Autowired dev.pointsman.gateway.identity.ApiKeyRepository apiKeys;
}
