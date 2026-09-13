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
import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-2, the flag-ON half of M-BODY-GATED (its own context — the flag is a boot property):
 * {@code pointsman.guardrails.expose-results-in-body=true} puts the {@code guardrail_results} mirror on
 * non-streamed JSON responses; streamed responses never carry it regardless (the SSE chunks are not
 * the place for a per-request annex); a clean chain still omits it (silence = clean, both surfaces).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr2-disclosure-body",
        "pointsman.guardrails.expose-results-in-body=true",
})
@ActiveProfiles("test")
class GuardrailDisclosureBodyApiTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @TestConfiguration
    static class ProbeGuardrail {
        @Bean
        Guardrail gr2BodyProbe() {
            // A MONITOR would-block on a fixed marker — flags only when the prompt asks for it.
            return new Guardrail() {
                @Override public String name() { return "gr2-body-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                @Override public GuardrailMode mode() { return GuardrailMode.MONITOR; }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    boolean marker = ctx.request().messages().stream()
                            .anyMatch(m -> m.content() != null && m.content().contains("FLAGME"));
                    return marker ? new GuardrailDecision.Block("guardrail_violation", "would block")
                                  : GuardrailDecision.ALLOW;
                }
            };
        }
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
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-gr2b").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr2b").issue(admin);
    }

    @Test
    @DisplayName("flag ON: the guardrail_results body mirror appears on a flagged sync response, matching the header")
    void bodyMirrorPresentWhenFlagOnAndSomethingToSay() {
        ResponseEntity<String> res = call(Map.of("model", "m-gr2b",
                "messages", List.of(Map.of("role", "user", "content", "please FLAGME now"))));
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=gr2-body-probe");
        assertThat(res.getBody())
                .contains("\"guardrail_results\"")
                .contains("\"flagged\":[\"gr2-body-probe\"]");
    }

    @Test
    @DisplayName("flag ON, clean chain: still no guardrail_results — silence = clean on both surfaces")
    void bodyMirrorAbsentOnCleanEvenWithFlagOn() {
        ResponseEntity<String> res = call(Map.of("model", "m-gr2b",
                "messages", List.of(Map.of("role", "user", "content", "clean prompt"))));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).doesNotContain("guardrail_results");
    }

    @Test
    @DisplayName("flag ON, streamed: the SSE body never carries guardrail_results (header-only on streams)")
    void bodyMirrorNeverOnStreamedResponses() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody("""
                        data: {"id":"c","object":"chat.completion.chunk","model":"m-gr2b","choices":[{"index":0,"delta":{"content":"reply"},"finish_reason":null}]}

                        data: {"id":"c","object":"chat.completion.chunk","model":"m-gr2b","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}

                        data: [DONE]

                        """)));
        ResponseEntity<String> res = call(Map.of("model", "m-gr2b", "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "please FLAGME now"))));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=gr2-body-probe");
        assertThat(res.getBody()).as("the annex never rides SSE chunks").doesNotContain("guardrail_results");
        assertThat(res.getBody()).contains("reply", "[DONE]").doesNotContain("\"error\"");
    }

    private ResponseEntity<String> call(Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }
}
