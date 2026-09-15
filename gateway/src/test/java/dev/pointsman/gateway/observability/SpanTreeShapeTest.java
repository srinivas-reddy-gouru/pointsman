package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE span-tree shape gate (and the slice's step-4 verification): one span tree per request,
 * rooted at Boot's server span, gateway seams as children at their real boundaries, and the
 * provider span coming from <b>Spring AI's own</b> ChatModel observation — never hand-rolled —
 * carrying the gen_ai.* semantic-convention attributes sourced from provider-reported usage.
 *
 * <p>The dynamic-adapter path (row-built ChatModels) shares the same ObservationRegistry by the
 * parity ctor, proven by {@code OpenAiCompatibleProviderTest
 * .dynamicChatModelsObserveThroughTheSharedObservationRegistry} — the bridge converts those
 * observations identically, so this test exercises the code-provider path only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
@WithSemanticCache   // the cache.lookup span belongs in the tree — unique prompts keep it a MISS
class SpanTreeShapeTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url",    openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.ollama.base-url",    openAiMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate restTemplate;

    private static final String OPENAI_CHAT_RESPONSE = """
            {
              "id": "chatcmpl-shape",
              "object": "chat.completion",
              "created": 1700000000,
              "model": "gpt-4o-mini",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "A traced answer."},
                "finish_reason": "stop"
              }],
              "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}
            }
            """;

    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Traced\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" stream.\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
          + "data: [DONE]\n\n";

    @BeforeEach
    void resetCapture() {
        OtelTestSpanConfig.reset();
        openAiMock.resetAll();
    }

    // ── sync: the full tree ───────────────────────────────────────────────────

    @Test
    void syncRequestEmitsOneTreeWithGatewaySeamsAndSpringAisGenAiProviderSpan() {
        stubSync();
        ResponseEntity<String> response = chat("Shape the sync tree, uniquely.", false);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));
        printTree(spans);

        SpanData server = one(spans, s -> s.getName().startsWith("http post /v1"));

        // One tree: every span shares the server span's traceId. Excluded: the root span of a scheduled
        // task that happened to finish inside the capture window (15 September estate: the one-second
        // `task usage-journal.replay` rooted its own trace between reset and snapshot). Such a span is not
        // part of any request; a request seam that lost its context would root a trace under its OWN name.
        assertThat(spans.stream().filter(s -> !isScheduledTaskRoot(s)).toList())
                .allSatisfy(s -> assertThat(s.getTraceId()).isEqualTo(server.getTraceId()));

        // The gateway seams, present as named spans in the tree.
        one(spans, named("identity.auth"));
        one(spans, named("guardrail.input"));
        one(spans, named("guardrail.output"));
        SpanData cacheLookup = one(spans, named("cache.lookup"));
        assertThat(str(cacheLookup, "pointsman.cache")).isEqualTo("MISS");
        SpanData route = one(spans, named("router.select"));
        assertThat(str(route, "pointsman.strategy")).isNotNull();
        assertThat(str(route, "pointsman.arm")).isEqualTo("openai:gpt-4o-mini");

        // O-1 (G-A): the RESOLVE span — the requested→resolved story with its reason and the E(r)
        // events. This is the span a support engineer reads to answer "why did it resolve there?".
        SpanData resolve = one(spans, named("model.resolve"));
        assertThat(str(resolve, "gen_ai.request.model")).isEqualTo("gpt-4o-mini");
        assertThat(str(resolve, "pointsman.model.resolved")).isEqualTo("gpt-4o-mini");   // O-2: the ONE name
        assertThat(str(resolve, "pointsman.resolution.reason")).isEqualTo("exact");
        assertThat(eventNames(resolve))
                .contains("allowset.computed", "capability.filtered", "resolved");
        assertThat(str(resolve, "pointsman.eligible.size")).isNotNull();

        // O-1 (G-C): the serving ATTEMPT span wraps the provider span — one per ladder attempt.
        SpanData attempt = one(spans, named("provider.attempt"));
        assertThat(str(attempt, "pointsman.arm")).isEqualTo("openai:gpt-4o-mini");
        assertThat(str(attempt, "pointsman.served")).isEqualTo("true");

        // The provider span is Spring AI's own observation (NOT hand-rolled): gen_ai.* attributes,
        // token counts equal to what the provider REPORTED (the same source the ledger uses).
        // Values are STRING-typed — Micrometer KeyValues are string/string, so the tracing bridge
        // emits "10" not int64 10 (a declared part of our semconv posture).
        SpanData provider = one(spans, s -> str(s, "gen_ai.operation.name") != null);
        assertThat(str(provider, "gen_ai.operation.name")).isEqualTo("chat");
        assertThat(str(provider, "gen_ai.system")).isEqualTo("openai");
        assertThat(str(provider, "gen_ai.request.model")).isEqualTo("gpt-4o-mini");
        assertThat(str(provider, "gen_ai.usage.input_tokens")).isEqualTo("10");
        assertThat(str(provider, "gen_ai.usage.output_tokens")).isEqualTo("4");

        // Request-level enrichment on the SERVER span: what Spring AI cannot know.
        assertThat(str(server, "pointsman.request.id")).isNotNull();
        assertThat(str(server, "pointsman.tenant")).isEqualTo("_anon");
        assertThat(str(server, "pointsman.model.resolved")).isEqualTo("gpt-4o-mini");
        assertThat(str(server, "pointsman.provider.selected")).isEqualTo("openai");
        assertThat(str(server, "pointsman.cost.usd")).isNotNull();

        // §10a — the correlation contract: the request is findable by BOTH ids. X-Trace-Id IS the
        // trace's id, and the root span's pointsman.request.id IS the echoed X-Request-ID.
        assertThat(response.getHeaders().getFirst("X-Trace-Id"))
                .as("X-Trace-Id returned and equal to the trace id")
                .isEqualTo(server.getTraceId());
        assertThat(str(server, "pointsman.request.id"))
                .as("pointsman.request.id on the root span equals the echoed X-Request-ID")
                .isEqualTo(response.getHeaders().getFirst("X-Request-ID"));

        // O-2 rename completeness: the retired names appear NOWHERE (renamed, not duplicated).
        assertNoAttributeAnywhere(spans, "pointsman.resolved_model");
    }

    /** Event names on a span (SpanData events carry names; the values ride as span tags). */
    private static List<String> eventNames(SpanData span) {
        return span.getEvents().stream().map(io.opentelemetry.sdk.trace.data.EventData::getName).toList();
    }

    /** O-2 rename completeness: {@code oldName} must not appear on ANY span in the capture. */
    private static void assertNoAttributeAnywhere(List<SpanData> spans, String oldName) {
        assertThat(spans.stream().filter(s -> str(s, oldName) != null).map(SpanData::getName))
                .as("retired attribute '%s' must appear on NO span (rename, not addition)", oldName)
                .isEmpty();
    }

    // ── streaming: stream flag + TTFT + a closing provider span ──────────────

    @Test
    void streamingRequestCarriesStreamFlagTtftAndAClosedProviderSpan() {
        stubStream();
        ResponseEntity<String> response = chat("Shape the streaming tree, uniquely.", true);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(response.getBody()).contains("[DONE]");

        // The provider span ends on the stream's terminal signal — await it explicitly.
        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> str(s, "gen_ai.operation.name") != null, Duration.ofSeconds(5));
        spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));
        printTree(spans);

        SpanData server = one(spans, s -> s.getName().startsWith("http post /v1"));
        // O-2: the stream flag is OURS (SemConv has no request-stream attribute — no invented gen_ai.*).
        assertThat(str(server, "pointsman.request.stream")).isEqualTo("true");
        // TTFT (seconds, at the first chunk emitted to the CLIENT), under the SemConv v1.37 name.
        assertThat(str(server, "gen_ai.server.time_to_first_token")).isNotNull();
        assertThat(Double.parseDouble(str(server, "gen_ai.server.time_to_first_token")))
                .isBetween(0.0, 30.0);
        // O-2 rename completeness: the retired names appear NOWHERE (renamed, not duplicated).
        assertNoAttributeAnywhere(spans, "gen_ai.request.stream");
        assertNoAttributeAnywhere(spans, "gen_ai.response.time_to_first_chunk");
        // Clean completion → serving enrichment landed before the span closed.
        assertThat(str(server, "pointsman.provider.selected")).isEqualTo("openai");
        assertThat(str(server, "pointsman.cost.usd")).isNotNull();

        // Spring AI's stream observation closed (it is IN the finished list) with gen_ai attrs —
        // and IN THE REQUEST'S TRACE: without the explicit contextCapture() in buildSseEmitter it
        // started as an orphan root (this assertion is what caught it).
        SpanData provider = one(spans, s -> str(s, "gen_ai.operation.name") != null);
        assertThat(provider.hasEnded()).isTrue();
        assertThat(str(provider, "gen_ai.request.model")).isEqualTo("gpt-4o-mini");
        assertThat(provider.getTraceId())
                .as("the streaming provider span must join the request's trace, not root its own")
                .isEqualTo(server.getTraceId());
    }

    // ── W3C inbound: our tree nests inside the caller's trace ─────────────────

    @Test
    void inboundTraceparentMakesOurServerSpanAChildOfTheCallersTrace() {
        stubSync();
        String callerTraceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String callerSpanId  = "00f067aa0ba902b7";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("traceparent", "00-" + callerTraceId + "-" + callerSpanId + "-01");
        restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(Map.of(
                        "model", "gpt-4o-mini",
                        "messages", List.of(Map.of("role", "user", "content", "W3C nesting, uniquely.")),
                        "stream", false), headers), String.class);

        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));
        SpanData server = one(spans, s -> s.getName().startsWith("http post /v1"));

        // Same trace as the caller; our server span's parent is the caller's span (remote parent).
        assertThat(server.getTraceId()).isEqualTo(callerTraceId);
        assertThat(server.getParentSpanContext().getSpanId()).isEqualTo(callerSpanId);
        assertThat(server.getParentSpanContext().isRemote()).isTrue();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private void stubSync() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(OPENAI_CHAT_RESPONSE)));
    }

    private void stubStream() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(OPENAI_STREAM_RESPONSE)));
    }

    private ResponseEntity<String> chat(String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", content)),
                "stream", stream);
        return restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private static Predicate<SpanData> named(String name) {
        return s -> s.getName().equals(name);
    }

    /** A root span from Spring's {@code @Scheduled} observation ("task <bean>.<method>"), never from a request. */
    private static boolean isScheduledTaskRoot(SpanData span) {
        return span.getName().startsWith("task ") && !span.getParentSpanContext().isValid();
    }

    private static String str(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    private static SpanData one(List<SpanData> spans, Predicate<SpanData> p) {
        List<SpanData> matches = spans.stream().filter(p).toList();
        assertThat(matches).as("exactly one matching span in:\n" + render(spans)).hasSize(1);
        return matches.get(0);
    }

    /** Renders the captured tree (names + nesting) — the shape evidence for the report. */
    private static String render(List<SpanData> spans) {
        StringBuilder sb = new StringBuilder();
        spans.stream()
                .sorted(Comparator.comparing(SpanData::getStartEpochNanos))
                .forEach(s -> sb.append(String.format("%-38s parent=%s kind=%s%n",
                        s.getName(),
                        s.getParentSpanContext().isValid()
                                ? name(spans, s.getParentSpanContext().getSpanId()) : "(root)",
                        s.getKind())));
        return sb.toString();
    }

    private static String name(List<SpanData> spans, String spanId) {
        return spans.stream().filter(s -> s.getSpanContext().getSpanId().equals(spanId))
                .map(SpanData::getName).findFirst().orElse("(remote)");
    }

    private static void printTree(List<SpanData> spans) {
        System.out.println("── captured span tree ──────────────────────────");
        System.out.print(render(spans));
        System.out.println("────────────────────────────────────────────────");
    }
}
