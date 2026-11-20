package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-4, invariant 10 — INTENT FIDELITY: the router's freedom equals the request's vagueness. A
 * request NAMING gpt-4o (a Target), with the BANDIT enabled and cheaper eligible alternatives on
 * the table, must body-match gpt-4o on EVERY upstream call across N requests — the strategy may
 * vary the DEPLOYMENT (provider arm), never the model. The same fixture addressed by its TIER
 * name (a RouteSet — the caller delegated the choice) legitimately reaches other models.
 *
 * <p>Flip-to-red mutation this must catch: widening the Target candidate narrowing to family
 * (or removing it) — the bandit would immediately leak requests to m-cheaper.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // TWO DEPLOYMENTS of gpt-4o (openai + anthropic arms) AND a cheaper different model in
        // the SAME group (the operator config pattern that makes Target-narrowing load-bearing:
        // without it, the bandit would leak named-gpt-4o requests onto m-cheaper — the
        // anti-vacuous mutation for this test).
        "pointsman.routing.groups.gpt-4o.strategy=bandit",
        "pointsman.routing.groups.gpt-4o.candidates[0].provider=openai",
        "pointsman.routing.groups.gpt-4o.candidates[0].model=gpt-4o",
        "pointsman.routing.groups.gpt-4o.candidates[0].weight=1",
        "pointsman.routing.groups.gpt-4o.candidates[1].provider=anthropic",
        "pointsman.routing.groups.gpt-4o.candidates[1].model=gpt-4o",
        "pointsman.routing.groups.gpt-4o.candidates[1].weight=1",
        "pointsman.routing.groups.gpt-4o.candidates[2].provider=openai",
        "pointsman.routing.groups.gpt-4o.candidates[2].model=m-cheaper",
        "pointsman.routing.groups.gpt-4o.candidates[2].weight=1",
        "pointsman.routing.groups.mixed-tier.strategy=bandit",
        "pointsman.routing.groups.mixed-tier.candidates[0].provider=openai",
        "pointsman.routing.groups.mixed-tier.candidates[0].model=gpt-4o",
        "pointsman.routing.groups.mixed-tier.candidates[0].weight=1",
        "pointsman.routing.groups.mixed-tier.candidates[1].provider=openai",
        "pointsman.routing.groups.mixed-tier.candidates[1].model=m-cheaper",
        "pointsman.routing.groups.mixed-tier.candidates[1].weight=1",
        "pointsman.bandit.enabled=true",
        "pointsman.bandit.policy-service-url=http://localhost:1",   // learner down → uniform prior (varies)
})
@ActiveProfiles("test")
class IntentFidelityInvariantTest {

    private static final int N = 24;

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    @BeforeEach
    void stubBothWires() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(okJson("""
                {"id":"msg_1","type":"message","role":"assistant","model":"gpt-4o",
                 "content":[{"type":"text","text":"x"}],
                 "stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}""")));
        RegistryFixture.registry()
                .model("gpt-4o").price("5", "15")
                .model("m-cheaper").price("1", "1").done()
                .install(providerRepo, modelRepo, modelRegistry);
    }

    @Test
    void namingTheModelPinsEveryUpstreamCallToItWhileTheArmMayVary() {
        Set<Integer> statuses = new HashSet<>();
        for (int i = 0; i < N; i++) {
            statuses.add(chat("gpt-4o", "intent fidelity " + i).getStatusCode().value());
        }
        assertThat(statuses).containsExactly(200);

        // EVERY upstream call — both wire shapes — body-matched the NAMED model…
        long openai = providerMock.countRequestsMatching(postRequestedFor(
                urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo("gpt-4o")))
                .build()).getCount();
        long anthropic = providerMock.countRequestsMatching(postRequestedFor(
                urlPathEqualTo("/v1/messages"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo("gpt-4o")))
                .build()).getCount();
        assertThat(openai + anthropic)
                .as("all %d requests body-matched gpt-4o (openai=%d anthropic=%d)", N, openai, anthropic)
                .isEqualTo(N);
        // …and NOTHING ever carried a different model.
        assertThat(providerMock.getAllServeEvents())
                .allSatisfy(event -> assertThat(event.getRequest().getBodyAsString())
                        .contains("gpt-4o").doesNotContain("m-cheaper"));
        // The DEPLOYMENT varied (uniform-prior bandit over two arms; P(all-one-arm) ≈ 2·0.5^24).
        assertThat(openai).as("both arms explored").isGreaterThan(0);
        assertThat(anthropic).isGreaterThan(0);
    }

    @Test
    void aTierNameDelegatesTheChoiceAndOtherModelsLegitimatelyAppear() {
        for (int i = 0; i < N; i++) {
            assertThat(chat("mixed-tier", "tier delegation " + i).getStatusCode().value())
                    .isEqualTo(200);
        }
        long cheaper = providerMock.countRequestsMatching(postRequestedFor(
                urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo("m-cheaper")))
                .build()).getCount();
        assertThat(cheaper)
                .as("a RouteSet (tier) legitimately reaches other models — the caller delegated")
                .isGreaterThan(0);
    }

    private ResponseEntity<String> chat(String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", content + " " + java.util.UUID.randomUUID()))), headers),
                String.class);
    }
}
