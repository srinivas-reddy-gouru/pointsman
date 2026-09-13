package dev.pointsman.gateway.guardrail;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-2 — {@code X-Guardrail-Result} end-to-end on real HTTP (Rulings G-A/G-B): the honesty layer.
 * Before this slice a MONITOR flag, a redaction, and a fail-open degradation were invisible to the
 * caller. Two programmable probe guardrails (INPUT + OUTPUT, behavior swapped per test through a
 * static seam) drive every disclosure channel through the REAL controller pipeline.
 *
 * <ul>
 *   <li><b>M-FLAG-VISIBLE</b> — a MONITOR would-block → 200, payload untouched, header
 *       {@code flagged=<rule>}. Was RED before the slice (no header existed).</li>
 *   <li><b>M-REDACT-DISCLOSED + M-NO-CONTENT-IN-HEADERS</b> — a redaction discloses
 *       {@code transformed=<rule>:<count>} with the REAL count, and the redacted value appears in
 *       NO response header (the sentinel — content-safety is absolute). Mutation: redact without
 *       recording (the lying surface) → red.</li>
 *   <li><b>M-SILENCE-IS-CLEAN</b> — a clean chain → the header is entirely ABSENT. Mutation: emit
 *       an empty header on clean → red.</li>
 *   <li><b>M-DEGRADED-OPEN-DISCLOSED</b> — a throwing MONITOR rule → {@code degraded=<rule>:open};
 *       a throwing ENFORCE rule → the GR-1 503 {@code guardrail_unavailable}, and NO
 *       X-Guardrail-Result (the envelope IS the disclosure).</li>
 *   <li><b>M-BUFFERED-BOTH-STAGES / M-LIVE-INPUT-ONLY</b> — the buffered SSE replay's header covers
 *       both stages (outcomes known before the first byte); a live stream's header carries
 *       INPUT-stage outcomes only — at HEAD output rules don't run on a live stream at all (only
 *       the enforcing-buffered and sync paths call applyOutput). Pinned as the documented limit.</li>
 *   <li><b>M-BODY-GATED (default half)</b> — with {@code expose-results-in-body} at its default
 *       (false), no {@code guardrail_results} field appears even when the header does. The flag-on
 *       half lives in {@code GuardrailDisclosureBodyApiTest} (its own context).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=gr2-disclosure")
@ActiveProfiles("test")
class GuardrailDisclosureApiTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    /** The programmable probes: each test swaps behavior through the static seams. */
    static final AtomicReference<Function<GuardrailContext, GuardrailDecision>> inputBehavior =
            new AtomicReference<>(ctx -> GuardrailDecision.ALLOW);
    static final AtomicReference<GuardrailMode> inputMode = new AtomicReference<>(GuardrailMode.MONITOR);
    static final AtomicReference<Function<GuardrailContext, GuardrailDecision>> outputBehavior =
            new AtomicReference<>(ctx -> GuardrailDecision.ALLOW);
    static final AtomicReference<Boolean> outputBuffers = new AtomicReference<>(false);

    @TestConfiguration
    static class ProbeGuardrails {
        @Bean
        Guardrail gr2InputProbe() {
            return new Guardrail() {
                @Override public String name() { return "gr2-input-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                @Override public GuardrailMode mode() { return inputMode.get(); }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    return inputBehavior.get().apply(ctx);
                }
            };
        }

        @Bean
        Guardrail gr2OutputProbe() {
            return new Guardrail() {
                @Override public String name() { return "gr2-output-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
                @Override public GuardrailMode mode() { return GuardrailMode.ENFORCE; }
                @Override public boolean requiresBufferedStream() { return outputBuffers.get(); }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    return outputBehavior.get().apply(ctx);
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
        inputBehavior.set(ctx -> GuardrailDecision.ALLOW);
        inputMode.set(GuardrailMode.MONITOR);
        outputBehavior.set(ctx -> GuardrailDecision.ALLOW);
        outputBuffers.set(false);
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply from provider"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-gr2").done().install(providerRepo, modelRepo, modelRegistry);
        key = ScopeChainFixture.chain().key("m-gr2").issue(admin);
    }

    // ── M-FLAG-VISIBLE ────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-FLAG-VISIBLE: a MONITOR would-block is a 200 with the payload untouched — and now the caller can SEE the flag")
    void monitorFlagIsVisibleToTheCaller() {
        inputMode.set(GuardrailMode.MONITOR);
        inputBehavior.set(ctx -> new GuardrailDecision.Block("guardrail_violation", "would block"));

        ResponseEntity<String> res = chat("hello there");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getBody()).contains("reply from provider");   // untouched
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("flagged=gr2-input-probe");
    }

    // ── M-REDACT-DISCLOSED + the content sentinel ─────────────────────────────

    @Test
    @DisplayName("M-REDACT-DISCLOSED: a redaction says transformed=<rule>:<count> with the REAL count — and the redacted value is in NO header")
    void redactionIsDisclosedWithCountAndNeverContent() {
        String secret = "alice.sentinel@example.com";
        inputMode.set(GuardrailMode.ENFORCE);
        inputBehavior.set(ctx -> {
            // the real counting path: PiiPatterns performs and counts the replacements
            var msgs = ctx.request().messages().stream().map(m -> {
                var r = dev.pointsman.gateway.guardrail.detect.PiiPatterns.redact(
                        m.content(), Set.of(dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type.EMAIL));
                return new ChatMessage(m.role(), r.text());
            }).toList();
            return GuardrailDecision.Redact.request(new ChatCompletionRequest(
                    ctx.request().model(), msgs, ctx.request().maxTokens(),
                    ctx.request().temperature(), ctx.request().stream()), 2);
        });

        ResponseEntity<String> res = chat("mail " + secret + " and bob.sentinel@example.com");

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("transformed=gr2-input-probe:2");
        // THE SENTINEL: the redacted value appears in no response header, ever (Ruling G-B)
        res.getHeaders().forEach((name, values) ->
                assertThat(values).as("header %s must never carry redacted content", name)
                        .noneMatch(v -> v.contains(secret) || v.contains("bob.sentinel")));
    }

    // ── M-SILENCE-IS-CLEAN ────────────────────────────────────────────────────

    @Test
    @DisplayName("M-SILENCE-IS-CLEAN: a clean chain sends NO X-Guardrail-Result at all — absence is the all-clear")
    void cleanChainSendsNoHeader() {
        ResponseEntity<String> res = chat("perfectly clean");
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().containsKey("X-Guardrail-Result"))
                .as("silence = clean: absent, never empty").isFalse();
    }

    // ── M-DEGRADED-OPEN-DISCLOSED (and the fail-closed contrast) ──────────────

    @Test
    @DisplayName("M-DEGRADED-OPEN-DISCLOSED: a throwing MONITOR rule → degraded=<rule>:open; a throwing ENFORCE rule → the GR-1 503, no header")
    void degradedOpenIsDisclosedAndFailClosedNeedsNoHeader() {
        inputMode.set(GuardrailMode.MONITOR);
        inputBehavior.set(ctx -> { throw new IllegalStateException("dependency down"); });
        ResponseEntity<String> open = chat("proceeds anyway");
        assertThat(open.getStatusCode().value()).isEqualTo(200);
        assertThat(open.getHeaders().getFirst("X-Guardrail-Result")).isEqualTo("degraded=gr2-input-probe:open");

        inputMode.set(GuardrailMode.ENFORCE);
        ResponseEntity<String> closed = chat("blocked by degradation");
        assertThat(closed.getStatusCode().value()).as("GR-1 unchanged: enforce fails closed").isEqualTo(503);
        assertThat(closed.getBody()).contains("guardrail_unavailable");
        assertThat(closed.getHeaders().containsKey("X-Guardrail-Result"))
                .as("fail-closed needs no header — the 503 envelope IS the disclosure").isFalse();
    }

    // ── streaming: buffered carries both stages; live carries input only ──────

    @Test
    @DisplayName("M-BUFFERED-BOTH-STAGES: the buffered SSE replay's header covers INPUT and OUTPUT outcomes")
    void bufferedReplayHeaderCoversBothStages() {
        inputMode.set(GuardrailMode.MONITOR);
        inputBehavior.set(ctx -> new GuardrailDecision.Block("guardrail_violation", "would block"));
        outputBuffers.set(true);   // enforcing output guardrail → buffer-and-replay
        outputBehavior.set(ctx -> GuardrailDecision.Redact.response(ctx.response(), 4));

        ResponseEntity<String> res = stream("stream me");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getContentType().toString()).contains("text/event-stream");
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("both stages known before the first byte")
                .isEqualTo("flagged=gr2-input-probe; transformed=gr2-output-probe:4");
    }

    @Test
    @DisplayName("M-LIVE-INPUT-ONLY: a live stream's header carries input outcomes only (output rules don't run on a live stream — the documented limit)")
    void liveStreamHeaderCarriesInputOnly() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody("""
                        data: {"id":"c","object":"chat.completion.chunk","model":"m-gr2","choices":[{"index":0,"delta":{"content":"reply"},"finish_reason":null}]}

                        data: {"id":"c","object":"chat.completion.chunk","model":"m-gr2","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}

                        data: [DONE]

                        """)));
        inputMode.set(GuardrailMode.MONITOR);
        inputBehavior.set(ctx -> new GuardrailDecision.Block("guardrail_violation", "would block"));
        outputBuffers.set(false);   // no enforcing-buffered output rule → live stream
        outputBehavior.set(ctx -> GuardrailDecision.Redact.response(ctx.response(), 9));   // must never surface

        ResponseEntity<String> res = stream("live stream");

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).contains("reply", "[DONE]").doesNotContain("\"error\"");
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result"))
                .as("input outcomes only; the output probe never ran")
                .isEqualTo("flagged=gr2-input-probe");
    }

    // ── M-BODY-GATED, the default half ────────────────────────────────────────

    @Test
    @DisplayName("M-BODY-GATED: with the flag at its default (off), no guardrail_results body field — even when the header discloses")
    void bodyExtensionAbsentByDefault() {
        inputMode.set(GuardrailMode.MONITOR);
        inputBehavior.set(ctx -> new GuardrailDecision.Block("guardrail_violation", "would block"));
        ResponseEntity<String> res = chat("hello");
        assertThat(res.getHeaders().getFirst("X-Guardrail-Result")).isNotNull();
        assertThat(res.getBody()).as("strict OpenAI shape is the default").doesNotContain("guardrail_results");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String content) {
        return call(Map.of("model", "m-gr2",
                "messages", List.of(Map.of("role", "user", "content", content))));
    }

    private ResponseEntity<String> stream(String content) {
        return call(Map.of("model", "m-gr2", "stream", true,
                "messages", List.of(Map.of("role", "user", "content", content))));
    }

    private ResponseEntity<String> call(Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }
}
