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
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-3 Pack 3 — the mutators' disclosure RIDES GR-2, not re-implemented: both rules enabled through
 * REAL boot config (not test doubles), a real request through the real pipeline, and the proof at
 * both ends of the wire — the {@code X-Guardrail-Result} header carries {@code add-prefix:1} and
 * {@code regex-replace:<n>} with n = the ACTUAL replacement count, and WireMock verifies the
 * provider RECEIVED the mutated payload (the injected system message + the masked text, with the
 * original codeword absent). Chain order is part of the pin: add-prefix (order 110) runs before
 * regex-replace (order 180), so the header lists them in that order — and the replacement sweep
 * covers the injected prefix too (one chain, redact-feeds-forward).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr3-mutators",
        "pointsman.guardrails.rules.add-prefix.enabled=true",
        "pointsman.guardrails.rules.add-prefix.content=Be concise.",
        "pointsman.guardrails.rules.add-prefix.target=system",
        "pointsman.guardrails.rules.regex-replace.enabled=true",
        "pointsman.guardrails.rules.regex-replace.pattern=(?i)codeword",
        "pointsman.guardrails.rules.regex-replace.replacement=[MASKED]",
})
@ActiveProfiles("test")
class MutatorDisclosureApiTest {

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

    private String key;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-gr3m").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr3m").issue(admin);
    }

    @Test
    @DisplayName("both mutators disclose through GR-2 with real counts, and the provider receives the mutated payload")
    void mutatorsDiscloseAndTheProviderSeesTheMutation() {
        ResponseEntity<String> res = call("say codeword and then CODEWORD again");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("chain order (add-prefix 110 before regex-replace 180), counts REAL: 1 injection, 2 replacements")
                .isEqualTo("transformed=add-prefix:1,regex-replace:2");

        // The other end of the wire: the provider got the MUTATED request.
        providerMock.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("Be concise."))          // the injected system message
                .withRequestBody(containing("[MASKED]")));
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("codeword")));           // the original never reaches the provider
    }

    @Test
    @DisplayName("no match → add-prefix still discloses its injection; regex-replace stays silent (no fabricated count)")
    void noMatchMeansNoRegexDisclosure() {
        ResponseEntity<String> res = call("perfectly ordinary prompt");
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("only the mutation that HAPPENED is disclosed")
                .isEqualTo("transformed=add-prefix:1");
    }

    private ResponseEntity<String> call(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr3m",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
