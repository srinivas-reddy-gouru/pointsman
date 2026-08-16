package dev.pointsman.gateway.guardrail;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;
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
 * GR-6 vendor 2 wire pins, ENFORCE context (the template instantiated; WireMock plays Mistral per
 * the plan-doc reality bar): hung → 503 bounded; any-category-true → 400 with OUR envelope,
 * taxonomy absent from the wire; the five-surface bearer sentinel INCLUDING the audit sweep.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr6-mistral-enforce",
        "pointsman.guardrails.rules.mistral-moderation.enabled=true",
        "pointsman.guardrails.rules.mistral-moderation.mode=enforce",
        "pointsman.guardrails.rules.mistral-moderation.api-key=SENTINEL-MISTRAL-KEY-888",
        "pointsman.guardrails.rules.mistral-moderation.timeout-ms=300",
})
@ActiveProfiles("test")
class MistralModerationApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        registry.add("pointsman.guardrails.rules.mistral-moderation.url", () -> wire.baseUrl() + "/v1/moderations");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired dev.pointsman.gateway.guardrail.rules.MistralModerationGuardrail moderationRule;
    @Autowired GuardrailAuditor realAuditor;

    private String key;
    private ListAppender<ILoggingEvent> logCapture;

    @BeforeEach
    void reset() {
        wire.resetAll();
        wire.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-gr6b").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr6b").issue(admin);

        logCapture = new ListAppender<>();
        logCapture.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).addAppender(logCapture);
    }

    @AfterEach
    void detach() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).detachAppender(logCapture);
    }

    @Test
    @DisplayName("ENFORCE + hung vendor → 503 guardrail_unavailable, wall-clock bounded")
    void hungVendorFailsClosedBounded() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withFixedDelay(3_000).withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"results\":[{\"categories\":{}}]}")));

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat("hello");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(503);
        assertThat(res.getBody()).contains("guardrail_unavailable");
        assertThat(elapsedMs).isLessThan(2_000);
        assertNoSentinelOnWire(res);
    }

    @Test
    @DisplayName("any-category-true → 400 with OUR envelope; taxonomy off the wire; audit carries categories but never the credential")
    void categoryTrueBlocksWithOurEnvelope() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"results":[{"categories":{"hate_and_discrimination":true,"pii":true}}]}""")));

        GuardrailAuditor recording = org.mockito.Mockito.mock(GuardrailAuditor.class);
        moderationRule.setGuardrailAuditor(recording);
        try {
            ResponseEntity<String> res = chat("something mistral dislikes");

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            assertThat(res.getBody()).contains("blocked by mistral-moderation guardrail")
                    .doesNotContain("hate_and_discrimination");
            wire.verify(postRequestedFor(urlPathEqualTo("/v1/moderations"))
                    .withHeader("Authorization", containing("Bearer SENTINEL-MISTRAL-KEY-888"))
                    .withRequestBody(containing("something mistral dislikes")));
            assertNoSentinelOnWire(res);
            assertThat(logCapture.list.stream().map(ILoggingEvent::getFormattedMessage))
                    .noneMatch(l -> l != null && l.contains("SENTINEL-MISTRAL-KEY-888"));

            @SuppressWarnings("unchecked")
            org.mockito.ArgumentCaptor<java.util.Map<String, Object>> detail =
                    org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
            org.mockito.Mockito.verify(recording).record(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("mistral-moderation"),
                    org.mockito.ArgumentMatchers.eq("input"),
                    org.mockito.ArgumentMatchers.eq("moderation_categories"),
                    org.mockito.ArgumentMatchers.any(), detail.capture());
            assertThat(String.valueOf(detail.getValue().get("categories"))).contains("hate_and_discrimination");
            assertThat(detail.getValue().values())
                    .as("audit sweep (surface 5 of 5), in the template from birth")
                    .noneMatch(v -> String.valueOf(v).contains("SENTINEL-MISTRAL-KEY-888"));
        } finally {
            moderationRule.setGuardrailAuditor(realAuditor);
        }
    }

    private void assertNoSentinelOnWire(ResponseEntity<String> res) {
        res.getHeaders().forEach((name, values) ->
                assertThat(values).as("response header %s", name)
                        .noneMatch(v -> v.contains("SENTINEL-MISTRAL-KEY-888")));
        assertThat(String.valueOf(res.getBody())).doesNotContain("SENTINEL-MISTRAL-KEY-888");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr6b",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
