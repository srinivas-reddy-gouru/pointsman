package dev.pointsman.gateway.routing.bandit;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.micrometer.core.instrument.MeterRegistry;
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

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The never-published-at-startup variant of the 1b SPOF proof: the policy service is DOWN from
 * boot (the parameters URL points at a closed port), no parameters ever arrive — and the gateway
 * serves anyway, sampling from the Beta(1,1) uniform prior, which is the Python sampler's own
 * cold-start rule rather than a separate defaults path. Never blocks, never fails; the
 * default-priors counter is the quiet seam slice 1c makes loud.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BanditColdStartTest {

    /** Provider stub only — the POLICY url deliberately points at a port nothing listens on. */
    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", () -> "http://localhost:1");   // dead from boot
        registry.add("pointsman.bandit.params-poll-ms", () -> "100");
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("pointsman.routing.groups.chat-bandit.strategy", () -> "bandit");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].model", () -> "gpt-4o-mini");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].weight", () -> "1");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;

    @Test
    void gatewayServesFromUniformPriorsWhenTheLearnerWasNeverUp() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""")));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (int i = 0; i < 10; i++) {
            // Unique prompt per request: the semantic cache is live in the test profile, and an
            // exact HIT would serve without routing — no decision, nothing to count.
            ResponseEntity<String> resp = rest.postForEntity(
                    "http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>("""
                            {"model":"chat-bandit","messages":[{"role":"user","content":"Hello there %d"}]}"""
                            .formatted(i), headers), String.class);
            assertThat(resp.getStatusCode().value())
                    .as("the learner has NEVER been reachable — requests must serve regardless")
                    .isEqualTo(200);
        }

        // Every one of those was a bandit decision on the uniform cold-start prior…
        assertThat(meters.get("gateway.bandit.decisions")
                .tag("provenance", "uniform_prior").counter().count())
                .isGreaterThanOrEqualTo(10.0);
        // …and no parameters were ever held.
        assertThat(meters.get("gateway.bandit.params.version").gauge().value()).isEqualTo(-1.0);
    }
}
