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
 * GR-6 vendor 1 wire pins, ENFORCE context — WireMock plays the OpenAI moderation endpoint (the
 * reality bar stated in the plan doc: SaaS vendors can't be containerized, so the contract is
 * coded from the pinned API docs and the malformed path fails safe; the estate never calls a real
 * vendor): ENFORCE + hung vendor → 503 bounded; flagged → 400 with OUR envelope and the vendor's
 * category taxonomy absent from the wire; the five-surface bearer sentinel.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr6-openai-enforce",
        "pointsman.guardrails.rules.openai-moderation.enabled=true",
        "pointsman.guardrails.rules.openai-moderation.mode=enforce",
        "pointsman.guardrails.rules.openai-moderation.api-key=SENTINEL-MOD-KEY-777",
        "pointsman.guardrails.rules.openai-moderation.timeout-ms=300",
})
@ActiveProfiles("test")
class OpenAiModerationApiTest {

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
        RegistryFixture.registry().model("m-gr6a").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr6a").issue(admin);

        logCapture = new ListAppender<>();
        logCapture.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).addAppender(logCapture);
    }

    @AfterEach
    void detach() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).detachAppender(logCapture);
    }

    @Test
    @DisplayName("ENFORCE + hung vendor → 503 guardrail_unavailable, wall-clock bounded (the abandon ceiling)")
    void hungVendorFailsClosedBounded() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withFixedDelay(3_000).withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"results\":[{\"flagged\":false}]}")));

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat("hello there");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(503);
        assertThat(res.getBody()).contains("guardrail_unavailable");
        assertThat(elapsedMs).isLessThan(2_000);
        assertNoSentinelOnWire(res);
    }

    @Autowired dev.pointsman.gateway.guardrail.rules.OpenAiModerationGuardrail moderationRule;
    @Autowired GuardrailAuditor realAuditor;

    @Test
    @DisplayName("flagged → 400 with OUR envelope; the vendor's taxonomy never on the wire; the bearer went to the vendor only — and the AUDIT detail carries the categories, never the credential (surface 5 of 5)")
    void flaggedBlocksWithOurEnvelope() {
        wire.stubFor(post(urlPathEqualTo("/v1/moderations")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"results":[{"flagged":true,"categories":{"violence":true,"self-harm":true}}]}""")));

        // The audit surface is a LIVE output for this rule (it deliberately writes the capped
        // categories there) — so it's the surface a careless edit could most plausibly leak the
        // credential onto. Capture via the public auditor seam, assert both directions.
        GuardrailAuditor recording = org.mockito.Mockito.mock(GuardrailAuditor.class);
        moderationRule.setGuardrailAuditor(recording);
        try {
            ResponseEntity<String> res = chat("something the vendor dislikes");

            assertThat(res.getStatusCode().value()).isEqualTo(400);
            assertThat(res.getBody()).contains("blocked by openai-moderation guardrail")
                    .doesNotContain("violence").doesNotContain("self-harm");
            wire.verify(postRequestedFor(urlPathEqualTo("/v1/moderations"))
                    .withHeader("Authorization", containing("Bearer SENTINEL-MOD-KEY-777"))
                    .withRequestBody(containing("something the vendor dislikes")));
            assertNoSentinelOnWire(res);
            assertThat(logCapture.list.stream().map(ILoggingEvent::getFormattedMessage))
                    .as("no log line carries the credential")
                    .noneMatch(l -> l != null && l.contains("SENTINEL-MOD-KEY-777"));

            @SuppressWarnings("unchecked")
            org.mockito.ArgumentCaptor<java.util.Map<String, Object>> detail =
                    org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
            org.mockito.Mockito.verify(recording).record(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("openai-moderation"),
                    org.mockito.ArgumentMatchers.eq("input"),
                    org.mockito.ArgumentMatchers.eq("moderation_categories"),
                    org.mockito.ArgumentMatchers.any(), detail.capture());
            String audited = String.valueOf(detail.getValue().get("categories"));
            assertThat(audited).as("the surface carries what it SHOULD").contains("violence");
            assertThat(detail.getValue().values())
                    .as("audit detail (surface 5 of 5): never the credential")
                    .noneMatch(v -> String.valueOf(v).contains("SENTINEL-MOD-KEY-777"));
        } finally {
            moderationRule.setGuardrailAuditor(realAuditor);   // never leak the mock into siblings
        }
    }

    private void assertNoSentinelOnWire(ResponseEntity<String> res) {
        res.getHeaders().forEach((name, values) ->
                assertThat(values).as("response header %s", name)
                        .noneMatch(v -> v.contains("SENTINEL-MOD-KEY-777")));
        assertThat(String.valueOf(res.getBody())).doesNotContain("SENTINEL-MOD-KEY-777");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr6a",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
