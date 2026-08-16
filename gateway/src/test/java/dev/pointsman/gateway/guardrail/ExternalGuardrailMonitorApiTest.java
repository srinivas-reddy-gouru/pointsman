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
 * GR-4, the MONITOR half (its own context — mode is boot config): a hung or failing webhook in
 * MONITOR fails OPEN — traffic proceeds — and the silent path gets its voice through GR-2:
 * {@code degraded=webhook:open} on the real header. The {@code log} check rides the same context:
 * a dead sink never affects traffic and discloses the same way.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr4-monitor",
        "pointsman.guardrails.rules.webhook.enabled=true",
        "pointsman.guardrails.rules.webhook.mode=monitor",
        "pointsman.guardrails.rules.webhook.timeout-ms=200",
})
@ActiveProfiles("test")
class ExternalGuardrailMonitorApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        registry.add("pointsman.guardrails.rules.webhook.url", () -> wire.baseUrl() + "/hook");
        registry.add("pointsman.guardrails.rules.webhook.allow-insecure-http", () -> "true");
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
        RegistryFixture.registry().model("m-gr4m").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr4m").issue(admin);
    }

    @Test
    @DisplayName("MONITOR + hung webhook → 200, traffic untouched, degraded=webhook:open on the real header")
    void monitorTimeoutFailsOpenWithTheDisclosure() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withFixedDelay(2_000).withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"verdict\":true}")));

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat("proceed please");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getBody()).contains("\"content\":\"ok\"");
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("the silent path has a voice (GR-2 exercised by the seam)")
                .isEqualTo("degraded=webhook:open");
        assertThat(elapsedMs).as("monitor's fail-open is bounded too").isLessThan(3_000);
    }

    @Test
    @DisplayName("MONITOR + webhook would-block → 200 + flagged=webhook (the GR-2 monitor verdict)")
    void monitorFalseVerdictFlags() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"verdict\":false}")));

        ResponseEntity<String> res = chat("would have been blocked");

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=webhook");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr4m",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
