package dev.pointsman.gateway.guardrail;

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
 * GR-6 vendor 3, the MONITOR half: hung vendor → 200 + {@code degraded=azure-content-safety:open};
 * severity-over-threshold → 200 + {@code flagged=azure-content-safety}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr6-azure-monitor",
        "pointsman.guardrails.rules.azure-content-safety.enabled=true",
        "pointsman.guardrails.rules.azure-content-safety.mode=monitor",
        "pointsman.guardrails.rules.azure-content-safety.timeout-ms=200",
})
@ActiveProfiles("test")
class AzureContentSafetyMonitorApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        registry.add("pointsman.guardrails.rules.azure-content-safety.url", wire::baseUrl);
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
        wire.stubFor(post(urlPathEqualTo("/contentsafety/text:shieldPrompt")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"userPromptAnalysis\":{\"attackDetected\":false},\"documentsAnalysis\":[]}")));
        RegistryFixture.registry().model("m-gr6cm").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr6cm").issue(admin);
    }

    @Test
    @DisplayName("MONITOR + hung vendor → 200 + degraded=azure-content-safety:open")
    void hungVendorFailsOpenWithDisclosure() {
        wire.stubFor(post(urlPathEqualTo("/contentsafety/text:analyze")).willReturn(aResponse()
                .withFixedDelay(2_000).withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"categoriesAnalysis\":[]}")));

        ResponseEntity<String> res = chat("proceed please");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .isEqualTo("degraded=azure-content-safety:open");
    }

    @Test
    @DisplayName("MONITOR + severity over threshold → 200 + flagged=azure-content-safety")
    void severityOverThresholdInMonitorDiscloses() {
        wire.stubFor(post(urlPathEqualTo("/contentsafety/text:analyze")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"categoriesAnalysis":[{"category":"Sexual","severity":4}]}""")));

        ResponseEntity<String> res = chat("would have been blocked");

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=azure-content-safety");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr6cm",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
