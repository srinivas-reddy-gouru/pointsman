package dev.pointsman.gateway.guardrail.detect;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-5, the MONITOR half (its own context): a down analyzer under MONITOR fails OPEN — traffic
 * proceeds — with the GR-2 {@code degraded=pii:open} disclosure. Rollout-gentle: shadow-first
 * deployments observe Presidio outages without them costing a single request.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr5-presidio-monitor",
        "pointsman.guardrails.pii.engine=presidio",
        "pointsman.guardrails.pii.presidio.timeout-ms=200",
        "pointsman.guardrails.rules.pii.enabled=true",
        "pointsman.guardrails.rules.pii.mode=monitor",
        "pointsman.guardrails.rules.pii.action=redact",
        "pointsman.guardrails.rules.pii.types[0]=EMAIL",
})
@ActiveProfiles("test")
class PresidioMonitorApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        registry.add("pointsman.guardrails.pii.presidio.url", () -> wire.baseUrl() + "/analyze");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;

    private String key;

    @BeforeEach
    void reset() {
        wire.resetAll();
        wire.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-gr5m").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr5m").issue(admin);
    }

    @Test
    @DisplayName("MONITOR + down analyzer → 200, traffic proceeds, degraded=pii:open on the real header")
    void monitorDownAnalyzerFailsOpenWithDisclosure() {
        wire.stubFor(post(urlPathEqualTo("/analyze")).willReturn(aResponse()
                .withFixedDelay(2_000).withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("[]")));

        ResponseEntity<String> res = chat("mail dave.pii@example.com please");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("the silent path has a voice — the shadow-first rollout signal")
                .isEqualTo("degraded=pii:open");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr5m",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
