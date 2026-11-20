package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Batch 53 / A2 - exact-tokenizer mode honours the documented resolution policy (the v1 release profile).
 *
 * <p>The counter used to run BEFORE resolution and looked the RAW requested name up as a row or a group, so an unknown or
 * omitted name - which {@code fallback-to-allowed} and a key's {@code default_model} are documented to serve - was a
 * 400 unsupported_request_control in tokenizer mode while estimate mode served it (live-matrix
 * {@code unknown_model_falls_back_to_an_allowed_model}, {@code omitted_model_falls_back_to_an_allowed_model},
 * {@code restricted_unknown_fallback}, {@code restricted_omitted_fallback}). Admission now resolves the authorised route
 * first and counts THAT route's encodings.
 *
 * <p>The count is observed on the wire: the provider stub returns no usage, so the gateway fills the response's
 * {@code usage.prompt_tokens} from the admitted count ({@code ModelRouter}: missing usage = the admission estimate). The
 * expected numbers are computed by the same {@link TokenEstimator} against a single row declaring each encoding, and the
 * prompt is chosen so the two encodings count it differently - so "counted with that model's encoding" is a fact the
 * test can fail on, not an assumption.
 *
 * <p>The GLOBAL policy here is {@code reject}: every fallback case sets the key's own {@code unknown_model}, so the
 * per-key-over-global precedence is in the tested path, and the strict global stays strict for keys that set nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.tokens.mode=tokenizer",
        "pointsman.resolution.unknown-model=reject",
        "pointsman.routing.groups.grp-mixed.strategy=priority",
        "pointsman.routing.groups.grp-mixed.candidates[0].provider=openai",
        "pointsman.routing.groups.grp-mixed.candidates[0].model=m-o200k",
        "pointsman.routing.groups.grp-mixed.candidates[0].weight=1",
        "pointsman.routing.groups.grp-mixed.candidates[1].provider=openai",
        "pointsman.routing.groups.grp-mixed.candidates[1].model=m-cl100k",
        "pointsman.routing.groups.grp-mixed.candidates[1].weight=1",
})
@ActiveProfiles("test")
class TokenizerModeResolutionTest {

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

    /** Counted differently by cl100k_base and o200k_base (asserted in {@link #theTwoEncodingsDisagreeOnThePrompt}). */
    private static final String PROMPT = "こんにちは世界、これは長めの日本語の文章です。 Mixed with some English words and code: {\"k\": [1, 2, 3]}";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        cooldownCache.clearAll();
        // An echo WITHOUT usage: the response's usage is then the gateway's admitted count.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}]}""")
                .withTransformers("response-template")));
        RegistryFixture.registry()
                .model("m-o200k").encoding("o200k_base").price("1", "1")
                .model("m-cl100k").encoding("cl100k_base").price("2", "2")
                .model("m-plain").price("3", "3")                     // declares no token_encoding
                .done()
                .install(providerRepo, modelRepo, modelRegistry);
    }

    // ── the documented fallback, now honoured ──────────────────────────────────

    @Test
    void anUnknownNameFallsBackToAnAllowedModelAndIsCountedWithThatModelsEncoding() throws Exception {
        String key = issue(List.of("m-o200k", "m-cl100k"), null, "fallback-to-allowed");

        ResponseEntity<String> res = chat(key, "zzz-not-a-model");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(served(res)).as("cheapest allowed model under fallback-to-allowed").isEqualTo("m-o200k");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution")).contains("fallback");
        assertThat(promptTokens(res)).isEqualTo(count("o200k_base"));
    }

    @Test
    void anOmittedModelIsServedByTheKeyDefaultAndCountedWithItsEncoding() throws Exception {
        // No per-key unknown_model: a blank name is the blank flow under every mode (the key default first).
        String key = issue(List.of("m-o200k", "m-cl100k"), "m-cl100k", null);

        ResponseEntity<String> omitted = chat(key, null);
        ResponseEntity<String> blank = chat(key, "");

        for (ResponseEntity<String> res : List.of(omitted, blank)) {
            assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
            assertThat(served(res)).isEqualTo("m-cl100k");
            assertThat(promptTokens(res)).isEqualTo(count("cl100k_base"));
        }
    }

    @Test
    void anOmittedModelWithNoDefaultFallsBackToAnAllowedModel() throws Exception {
        String key = issue(List.of("m-o200k", "m-cl100k"), null, "fallback-to-allowed");

        ResponseEntity<String> res = chat(key, null);

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(served(res)).isEqualTo("m-o200k");
        assertThat(promptTokens(res)).isEqualTo(count("o200k_base"));
    }

    @Test
    void aFallbackNeverLeavesTheKeysAllowSet() throws Exception {
        // m-o200k is the cheapest model in the CATALOG; the key may use only m-cl100k.
        String key = issue(List.of("m-cl100k"), null, "fallback-to-allowed");

        ResponseEntity<String> res = chat(key, "zzz-not-a-model");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(served(res)).isEqualTo("m-cl100k");
        assertThat(promptTokens(res)).isEqualTo(count("cl100k_base"));
        assertUpstreamNever("m-o200k");
    }

    // ── strict stays strict ────────────────────────────────────────────────────

    @Test
    void anUnknownNameUnderTheGlobalRejectIsTheDocumentedRefusal() {
        String key = issue(List.of("m-o200k", "m-cl100k"), null, null);   // nothing per key: global reject

        ResponseEntity<String> res = chat(key, "zzz-not-a-model");

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody()).contains("model_unresolvable");
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    }

    @Test
    void resolveOnlyResolvesALadderNameButRefusesAnUnresolvableOne() throws Exception {
        String key = issue(List.of("m-o200k", "m-cl100k"), null, "resolve-only");

        ResponseEntity<String> prefixed = chat(key, "m-o200k-2026-01-01");
        assertThat(prefixed.getStatusCode().value()).as(prefixed.getBody()).isEqualTo(200);
        assertThat(served(prefixed)).isEqualTo("m-o200k");
        assertThat(promptTokens(prefixed)).isEqualTo(count("o200k_base"));

        ResponseEntity<String> unknown = chat(key, "zzz-not-a-model");
        assertThat(unknown.getStatusCode().value()).isEqualTo(400);
        assertThat(unknown.getBody()).contains("model_unresolvable");
    }

    @Test
    void aModelOutsideTheAllowSetIsForbiddenBeforeItIsCountedOrDispatched() {
        String key = issue(List.of("m-o200k"), null, "fallback-to-allowed");

        // m-plain declares no encoding: counting it first would have answered 400 and hidden the permission signal.
        for (String model : List.of("m-plain", "m-cl100k")) {
            ResponseEntity<String> res = chat(key, model);
            assertThat(res.getStatusCode().value()).as(model + ": " + res.getBody()).isEqualTo(403);
            assertThat(res.getBody()).contains("model_not_allowed");
        }
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    }

    // ── groups and unsupported encodings ───────────────────────────────────────

    @Test
    void aGroupWithMixedEncodingsIsCountedAtTheLargestCount() throws Exception {
        // reject accepts exact model ids only (a group name is model_unresolvable there); resolve-only names groups.
        String key = issue(List.of("m-o200k", "m-cl100k"), null, "resolve-only");

        ResponseEntity<String> res = chat(key, "grp-mixed");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(promptTokens(res)).isEqualTo(Math.max(count("o200k_base"), count("cl100k_base")));
    }

    @Test
    void aFallbackTargetWithNoDeclaredEncodingIsAnExplicitRefusal() {
        String key = issue(List.of("m-plain"), null, "fallback-to-allowed");

        ResponseEntity<String> res = chat(key, "zzz-not-a-model");

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody()).contains("unsupported_request_control").contains("token_encoding");
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    }

    // ── the window that matters is the serving candidate's ─────────────────────

    @Test
    void aDefaultTooSmallForTheCountedPromptIsSkippedForAnAllowedModelThatFits() throws Exception {
        RegistryFixture.registry()
                .model("m-small").encoding("o200k_base").price("1", "1").context(20)
                .model("m-big").encoding("o200k_base").price("5", "5").context(100_000)
                .done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = issue(List.of("m-small", "m-big"), "m-small", "fallback-to-allowed");

        ResponseEntity<String> res = chat(key, "zzz-not-a-model");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(served(res)).isEqualTo("m-big");
        assertThat(promptTokens(res)).isEqualTo(count("o200k_base")).isGreaterThan(20);
        assertUpstreamNever("m-small");
    }

    @Test
    void aFallbackRungTooSmallForTheCountedPromptIsNeverDispatched() {
        RegistryFixture.registry()
                .model("m-a").encoding("o200k_base").family("fam-w").context(100_000)
                .model("m-tiny").encoding("o200k_base").family("fam-w").context(20)
                .done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = issue(List.of("m-a", "m-tiny"), null, null);
        failModel("m-a");

        ResponseEntity<String> res = chat(key, "m-a");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(503);
        assertUpstreamNever("m-tiny");
    }

    @Test
    void aFallbackRungWhoseEncodingWasNotCountedIsNeverDispatched() {
        // The request was counted with m-a's o200k_base table; m-c (cl100k_base) would be served on a count - and a
        // context fit and a reservation - that was never computed with its own table.
        RegistryFixture.registry()
                .model("m-a").encoding("o200k_base").family("fam-v").context(100_000)
                .model("m-c").encoding("cl100k_base").family("fam-v").context(100_000)
                .done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = issue(List.of("m-a", "m-c"), null, null);
        failModel("m-a");

        ResponseEntity<String> res = chat(key, "m-a");

        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(503);
        assertUpstreamNever("m-c");
    }

    @Test
    void theTwoEncodingsDisagreeOnThePrompt() {
        assertThat(count("o200k_base")).isNotEqualTo(count("cl100k_base"));
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private String issue(List<String> allowed, String defaultModel, String unknownModel) {
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("tok-" + UUID.randomUUID(), null, null, null,
                IdentityAdminService.LimitSpec.NONE, allowed, null, defaultModel, KeyKind.SERVICE, null));
        if (unknownModel != null) {
            admin.updateKeyPolicy(issued.key().getId(), defaultModel, unknownModel, null, null);
        }
        return issued.rawKey();
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        Map<String, Object> body = new LinkedHashMap<>();
        if (model != null) {
            body.put("model", model);
        }
        body.put("messages", List.of(Map.of("role", "user", "content", PROMPT)));
        body.put("max_tokens", 5);
        return rest.postForEntity("/v1/chat/completions", new HttpEntity<>(body, headers), String.class);
    }

    private void failModel(String model) {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model)))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json").withBody("{\"error\":{\"message\":\"down\"}}")));
    }

    private void assertUpstreamNever(String model) {
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model))));
    }

    private static String served(ResponseEntity<String> res) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(res.getBody()).path("model").asText();
    }

    private static long promptTokens(ResponseEntity<String> res) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(res.getBody())
                .path("usage").path("prompt_tokens").asLong();
    }

    /** The prompt counted by the gateway's own counter against one row declaring {@code encoding}. */
    private static long count(String encoding) {
        var registry = mock(ModelRegistry.class);
        var snapshot = mock(RegistrySnapshot.class);
        var row = mock(RegistrySnapshot.ModelEntry.class);
        when(registry.snapshot()).thenReturn(snapshot);
        when(snapshot.entry("row")).thenReturn(row);
        when(row.capabilities()).thenReturn(Map.of("token_encoding", encoding));
        @SuppressWarnings("unchecked")
        var provider = (org.springframework.beans.factory.ObjectProvider<ModelRegistry>)
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(registry);
        when(provider.getIfAvailable()).thenReturn(registry);
        return new TokenEstimator(4096, "tokenizer", provider).promptEstimate(
                new ChatCompletionRequest("row", List.of(new ChatMessage("user", PROMPT)), 5, null, false));
    }
}
