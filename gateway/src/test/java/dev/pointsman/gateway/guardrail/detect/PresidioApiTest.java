package dev.pointsman.gateway.guardrail.detect;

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
 * GR-5 wire pins, presidio ENFORCE context (WireMock plays the analyzer — deterministic, no
 * containers; the real-image proof is the hardening tier):
 * <ul>
 *   <li><b>M-RULING-R (by name)</b> — "a failing PII redactor currently lets traffic through" was
 *       G-2's motivating hypothetical; with Presidio the redactor genuinely IS down here, and
 *       effective-ENFORCE fails CLOSED: 503 {@code guardrail_unavailable}, wall-clock bounded.
 *       The founding case of the fail-behavior arc, answered on real HTTP.</li>
 *   <li><b>M-COUNTED-DISCLOSURE</b> — {@code transformed=pii:2} with n = spans actually replaced,
 *       the same producer id across engines (disclosure continuity).</li>
 *   <li><b>M-BOTH-ENDS</b> — the sentinel PII values are absent from the provider-bound payload
 *       (the Pack-3 idiom), and the analyzer received them (it's the classifier — that's the
 *       point).</li>
 *   <li><b>M-ENGINE-SWITCH (positive half)</b> — presidio configured → the analyzer endpoint is
 *       actually called. The negative half (regex default → never called) lives in
 *       {@code PiiEngineDefaultTest}.</li>
 *   <li><b>M-APIKEY-SENTINEL</b> — the api-key reaches the analyzer request (the one place) and no
 *       log line, response header, or response body carries it (GR-4's five-surface discipline;
 *       exception-message safety is transport-structural).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=gr5-presidio-enforce",
        "pointsman.guardrails.pii.engine=presidio",
        "pointsman.guardrails.pii.presidio.api-key=SENTINEL-PII-KEY-4242",
        "pointsman.guardrails.pii.presidio.timeout-ms=300",
        "pointsman.guardrails.rules.pii.enabled=true",
        "pointsman.guardrails.rules.pii.mode=enforce",
        "pointsman.guardrails.rules.pii.action=redact",
        "pointsman.guardrails.rules.pii.types[0]=EMAIL",
})
@ActiveProfiles("test")
class PresidioApiTest {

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
        RegistryFixture.registry().model("m-gr5").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr5").issue(admin);

        logCapture = new ListAppender<>();
        logCapture.start();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).addAppender(logCapture);
    }

    @AfterEach
    void detach() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("ROOT")).detachAppender(logCapture);
    }

    @Test
    @DisplayName("M-COUNTED-DISCLOSURE + M-BOTH-ENDS: transformed=pii:2 on the wire; the provider never sees the PII; the analyzer did")
    void countedDisclosureAndBothEnds() {
        // The prompt: "mail alice.pii@example.com and bob.pii@example.com now" — the two sentinel
        // emails at known offsets. Content: "mail " = 5, first email 5..30 (25 chars), " and " 30..35,
        // second 35..58 (23)... offsets supplied by the stub below against the EXACT prompt.
        String prompt = "mail alice.pii@example.com and bob.pii@example.com ok";
        wire.stubFor(post(urlPathEqualTo("/analyze")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        [ {"entity_type":"EMAIL_ADDRESS","start":5,"end":26,"score":0.95},
                          {"entity_type":"EMAIL_ADDRESS","start":31,"end":50,"score":0.95} ]""")));

        ResponseEntity<String> res = chat(prompt);

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("the SAME producer id across engines — disclosure continuity")
                .isEqualTo("transformed=pii:2");
        // both ends: the provider never sees the PII…
        wire.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("alice.pii@example.com")));
        wire.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("[REDACTED_EMAIL]")));
        // …and the analyzer DID (it's the classifier — that's the point), with the api-key attached
        wire.verify(postRequestedFor(urlPathEqualTo("/analyze"))
                .withRequestBody(containing("alice.pii@example.com"))
                .withRequestBody(containing("EMAIL_ADDRESS"))
                .withHeader("X-API-Key", containing("SENTINEL-PII-KEY-4242")));
        assertNoApiKeyOnOurWire(res);
    }

    @Test
    @DisplayName("M-RULING-R by name: the PII redactor is DOWN and effective-ENFORCE fails CLOSED — the founding hypothetical, answered")
    void rulingR_downRedactorFailsClosed() {
        wire.stubFor(post(urlPathEqualTo("/analyze")).willReturn(aResponse()
                .withFixedDelay(3_000).withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("[]")));

        long t0 = System.nanoTime();
        ResponseEntity<String> res = chat("mail carol.pii@example.com please");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(res.getStatusCode().value())
                .as("G-2's motivating case: a failing PII redactor must NOT let traffic through (body: %s)",
                        res.getBody())
                .isEqualTo(503);
        assertThat(res.getBody()).contains("guardrail_unavailable");
        assertThat(elapsedMs).as("bounded by the socket-level timeout, throw path included").isLessThan(2_000);
        // and the unredacted content never reached the provider on the failure path either
        wire.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("carol.pii@example.com")));
        assertNoApiKeyOnOurWire(res);
    }

    @Test
    @DisplayName("M-APIKEY-SENTINEL: across scenarios, the api-key is in no captured log line")
    void apiKeyInNoLogLine() {
        wire.stubFor(post(urlPathEqualTo("/analyze")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("[]")));
        chat("clean prompt");
        List<String> lines = logCapture.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).noneMatch(l -> l != null && l.contains("SENTINEL-PII-KEY-4242"));
    }

    private void assertNoApiKeyOnOurWire(ResponseEntity<String> res) {
        res.getHeaders().forEach((name, values) ->
                assertThat(values).as("response header %s", name)
                        .noneMatch(v -> v.contains("SENTINEL-PII-KEY-4242")));
        assertThat(String.valueOf(res.getBody())).doesNotContain("SENTINEL-PII-KEY-4242");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-gr5",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }
}
