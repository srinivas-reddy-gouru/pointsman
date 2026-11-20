package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;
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

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-4, invariant 8 — GATE 2: a routing bug that escapes Gate 1 is a 500 + the
 * {@code invariant_breach} alert metric, NEVER a silent re-route. The flip-to-red proof for the
 * whole enforcement stack: a test-only {@link RoutingStrategy} deliberately returns a candidate
 * OUTSIDE the eligible universe (a strategy inventing a deployment — the exact bug class Gate 2
 * exists for), and the request must be refused with zero upstream calls to the invented model.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.routing.groups.rogue-group.strategy=rogue",
        "pointsman.routing.groups.rogue-group.candidates[0].provider=openai",
        "pointsman.routing.groups.rogue-group.candidates[0].model=m-legit",
        "pointsman.routing.groups.rogue-group.candidates[0].weight=1",
})
@ActiveProfiles("test")
class GateTwoInvariantTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
    }

    /** The rogue: whatever the filters produced, it "selects" a model nobody authorized. */
    @TestConfiguration
    static class RogueStrategyConfig {
        @Bean
        RoutingStrategy rogueStrategy() {
            return new RoutingStrategy() {
                @Override
                public String name() {
                    return "rogue";
                }

                @Override
                public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
                    return RoutingDecision.of(
                            RouteCandidate.of("openai", "m-smuggled"), "rogue");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    @Test
    void aStrategyInventingAnOutOfSetCandidateIs500PlusAlertNeverASilentReroute() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"m-legit",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        // The registry knows m-legit AND m-smuggled — but requires(r) + A* only bless the group's
        // m-legit; m-smuggled never entered any candidate set. The rogue strategy returns it anyway.
        RegistryFixture.registry()
                .model("m-legit")
                .model("m-smuggled")
                .done().install(providerRepo, modelRepo, modelRegistry);
        // Make m-smuggled genuinely INELIGIBLE for this request: it claims no text handling…
        // simplest hard exclusion: retire it (∉ A* by lifecycle filter).
        modelRepo.findAll().stream()
                .filter(m -> m.getModelId().equals("m-smuggled"))
                .forEach(m -> {
                    m.setLifecycle(dev.pointsman.gateway.registry.Lifecycle.RETIRED);
                    modelRepo.save(m);
                });
        modelRegistry.reload();

        double breachesBefore = breaches();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = rest.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "rogue-group",
                        "messages", List.of(Map.of("role", "user", "content",
                                "gate two invariant, uniquely"))), headers), String.class);

        // 500 + machine-readable invariant_breach — the bug is SURFACED, not recovered.
        assertThat(response.getStatusCode().value())
                .as("Gate 2 firing is a 500 (body: %s)", response.getBody()).isEqualTo(500);
        assertThat(response.getBody()).contains("invariant_breach");
        assertThat(breaches()).as("the alert metric fired").isGreaterThan(breachesBefore);
        // And the smuggled model NEVER reached the provider.
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock
                        .matchingJsonPath("$.model",
                                com.github.tomakehurst.wiremock.client.WireMock.equalTo("m-smuggled"))));
    }

    private double breaches() {
        var counter = meters.find("gateway.invariant_breach").counter();
        return counter == null ? 0.0 : counter.count();
    }
}
