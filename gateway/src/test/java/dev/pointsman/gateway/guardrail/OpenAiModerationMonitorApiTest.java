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
 * GR-6 vendor 1, the MONITOR half (its own context — the MONITOR-first rollout doctrine): a hung
 * vendor fails OPEN with {@code degraded=openai-moderation:open}; a flagged verdict is a 200 with
 * {@code flagged=openai-moderation} — the caller sees what enforcement WOULD have done.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr6-openai-monitor",
        "pointsman.guardrails.rules.openai-moderation.enabled=true",
        "pointsman.guardrails.rules.openai-moderation.mode=monitor",
        "pointsman.guardrails.rules.openai-moderation.timeout-ms=200",
})
@ActiveProfiles("test")
class OpenAiModerationMonitorApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        registry.add("pointsman.guardrails.rules.openai-moderation.url", () -> wire.baseUrl() + "/v1/moderations");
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
        RegistryFixture.registry().model("m-gr6am").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr6am").issue(admin);
    }

    @Test
    @DisplayName("MONITOR + hung vendor → 200 + degraded=openai-moderation:open")
    void hungVendorFailsOpenWithDisclosure() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withFixedDelay(2_000).withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"results\":[{\"flagged\":false}]}")));

        ResponseEntity<String> res = chat("proceed please");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .isEqualTo("degraded=openai-moderation:open");
    }

    @Test
    @DisplayName("MONITOR + flagged → 200 + flagged=openai-moderation (what enforcement WOULD have done)")
    void flaggedInMonitorDiscloses() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"results":[{"flagged":true,"categories":{"violence":true}}]}""")));

        ResponseEntity<String> res = chat("would have been blocked");

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=openai-moderation");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr6am",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
