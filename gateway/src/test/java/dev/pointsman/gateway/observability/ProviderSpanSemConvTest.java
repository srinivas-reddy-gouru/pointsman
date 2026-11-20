package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * O-2 — the provider/attempt gen_ai.* attribute set on a FALLBACK, where naming honesty matters most:
 * the requested model and the SERVING model differ, and {@code gen_ai.response.model} must name the one
 * that actually served (matching the response body), not the request. Phase-0 first ran this as the
 * empirical probe of what Spring AI's own span carries; the assertions now pin the completed set.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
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
class ProviderSpanSemConvTest {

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

    @Test
    void onAFallbackTheServingProviderSpanNamesTheModelThatActuallyServed() throws Exception {
        RegistryFixture.registry().model("m-dual").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual").issue(admin);
        // Force the A→B fallback: openai 500s m-dual, anthropic serves it.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-dual")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"boom\"}}")));

        ResponseEntity<String> res = chat(key, "m-dual");
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        String bodyModel = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(res.getBody()).path("model").asText();

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));

        // Spring AI's own provider span (Phase-0 probe finding): gen_ai.response.model and
        // finish_reasons ARE emitted natively — the SERVING one must name the model that served,
        // matching the response body, even though the request went through a fallback.
        SpanData servingProvider = spans.stream()
                .filter(s -> str(s, "gen_ai.operation.name") != null)
                .filter(s -> s.getStatus().getStatusCode() != io.opentelemetry.api.trace.StatusCode.ERROR)
                .findFirst().orElseThrow();
        assertThat(str(servingProvider, "gen_ai.response.model"))
                .as("gen_ai.response.model = the model that ACTUALLY served (== response body)")
                .isEqualTo("m-dual").isEqualTo(bodyModel);
        // String-typed like all bridged KeyValues (the declared posture — same as the "10" token counts).
        assertThat(str(servingProvider, "gen_ai.response.finish_reasons"))
                .as("finish_reasons present natively (Spring AI)").contains("end_turn");
        assertThat(str(servingProvider, "gen_ai.system"))
                .as("the serving call came from the fallback provider").isEqualTo("anthropic");

        // O-2 completion: the gateway-owned attempt spans carry the v1.37 provider name
        // (gen_ai.provider.name — gen_ai.system above is the deprecated predecessor Spring AI emits).
        List<SpanData> attempts = spans.stream().filter(s -> s.getName().equals("provider.attempt"))
                .sorted(Comparator.comparing(SpanData::getStartEpochNanos)).toList();
        assertThat(attempts).hasSize(2);
        assertThat(str(attempts.get(0), "gen_ai.provider.name")).isEqualTo("openai");
        assertThat(str(attempts.get(1), "gen_ai.provider.name")).isEqualTo("anthropic");
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "semconv probe " + UUID.randomUUID()))), headers), String.class);
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}
