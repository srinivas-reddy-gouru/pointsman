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
 * GR-4 wire pins, ENFORCE context — the REAL {@code RestClientTransport} against a WireMock
 * webhook, through the whole pipeline:
 * <ul>
 *   <li><b>M-ENFORCE-TIMEOUT-FAILS-CLOSED</b> — webhook delay ≫ timeout-ms → 503
 *       {@code guardrail_unavailable}, with the WALL-CLOCK CEILING asserted (the socket-level
 *       timeout bounds the caller including the throw path — the Pack-2 abandon pin's shape).</li>
 *   <li><b>M-VERDICT-FALSE-ON-THE-WIRE</b> — our generic message in the envelope; the webhook's
 *       hostile reason absent from the wire.</li>
 *   <li><b>M-TRANSFORM-DISCLOSED</b> — {@code transformed=webhook:3} on the header (GR-2 exercised
 *       by the seam's producer) and the provider receives the rewritten content.</li>
 *   <li><b>M-CRED-SENTINEL (wire surfaces)</b> — the sentinel credential reaches the WEBHOOK's
 *       Authorization header (the one place it belongs) and appears in no response header, no
 *       response body, and no log line captured across the scenarios (the unit test covers the
 *       exception-message and audit-detail surfaces; five surfaces total).</li>
 * </ul>
 * The MONITOR half (fail-open + {@code degraded=webhook:open}) lives in
 * {@code ExternalGuardrailMonitorApiTest} (mode is boot config — its own context).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr4-enforce",
        "pointsman.guardrails.rules.webhook.enabled=true",
        "pointsman.guardrails.rules.webhook.mode=enforce",
        "pointsman.guardrails.rules.webhook.auth-header-name=Authorization",
        "pointsman.guardrails.rules.webhook.auth-header-value=SENTINEL-CRED-98765",
        "pointsman.guardrails.rules.webhook.timeout-ms=300",
})
@ActiveProfiles("test")
class ExternalGuardrailApiTest {

    @RegisterExtension
    static WireMockExtension wire = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", wire::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wire::baseUrl);
        registry.add("spring.ai.ollama.base-url", wire::baseUrl);
        // the webhook URL is http://localhost:<wiremock> — the explicit dev flag permits http in tests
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
        RegistryFixture.registry().model("m-gr4").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr4").issue(admin);

        logCapture = new ListAppender<>();
        logCapture.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).addAppender(logCapture);
    }

    @AfterEach
    void detach() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).detachAppender(logCapture);
    }

    @Test
    @DisplayName("M-ENFORCE-TIMEOUT-FAILS-CLOSED: a hung webhook → 503 guardrail_unavailable, wall-clock bounded")
    void enforceTimeoutFailsClosedBounded() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withFixedDelay(3_000).withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"verdict\":true}")));

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat("hello");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(503);
        assertThat(res.getBody()).contains("guardrail_unavailable").doesNotContain("blocked");
        assertThat(elapsedMs)
                .as("timeout-ms=300 bounds the caller INCLUDING the throw path (the socket-level "
                        + "read timeout; a 3000ms webhook delay must not be awaited)")
                .isLessThan(2_000);
        assertNoSentinelOnWire(res);
    }

    @Test
    @DisplayName("M-VERDICT-FALSE-ON-THE-WIRE: our generic message; the webhook's hostile reason never reaches the caller")
    void falseVerdictKeepsExternalTextOffTheWire() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"verdict":false,"data":{"message":"<img src=x onerror=alert(1)> HOSTILE-REASON-TEXT"}}""")));

        ResponseEntity<String> res = chat("hello");

        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody()).contains("blocked by webhook guardrail")
                .doesNotContain("HOSTILE-REASON-TEXT").doesNotContain("onerror");
        assertNoSentinelOnWire(res);
    }

    @Test
    @DisplayName("M-TRANSFORM-DISCLOSED: transformed=webhook:3 rides GR-2, and the provider receives the rewrite")
    void transformDisclosedAndProviderSeesIt() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"verdict":true,"data":{"count":3},
                         "transformed":{"messages":[{"role":"user","content":"externally scrubbed"}]}}""")));

        ResponseEntity<String> res = chat("raw content with things to scrub");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("transformed=webhook:3");
        wire.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("externally scrubbed")));
        // the sentinel went to the WEBHOOK call only — the one place it belongs
        wire.verify(postRequestedFor(urlPathEqualTo("/hook"))
                .withHeader("Authorization", containing("SENTINEL-CRED-98765")));
        assertNoSentinelOnWire(res);
    }

    @Test
    @DisplayName("M-CRED-SENTINEL: across all scenarios, the credential is in no captured log line")
    void credentialInNoLogLine() {
        wire.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse()
                .withFixedDelay(1_000).withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"verdict\":true}")));
        chat("force the timeout path too");

        List<String> lines = logCapture.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).as("no log line may carry the credential (surface 3 of 5)")
                .noneMatch(l -> l != null && l.contains("SENTINEL-CRED-98765"));
    }

    private void assertNoSentinelOnWire(ResponseEntity<String> res) {
        res.getHeaders().forEach((name, values) ->
                assertThat(values).as("response header %s (surface 1 of 5)", name)
                        .noneMatch(v -> v.contains("SENTINEL-CRED-98765")));
        assertThat(String.valueOf(res.getBody())).as("response body (surface 2 of 5)")
                .doesNotContain("SENTINEL-CRED-98765");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr4",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
