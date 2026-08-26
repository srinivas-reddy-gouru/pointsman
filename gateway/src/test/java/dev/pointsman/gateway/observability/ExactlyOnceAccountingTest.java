package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * MECHANICAL GATE (b): exactly-once accounting — request/token/cost accounting lands EXACTLY once
 * per request across the sync, streaming, cache-hit, and error paths, with provider-reported token
 * counts (never doubled by a retry, never dropped by a path that forgot to record).
 *
 * <p>This guards the reconcile seam against the double-count failure class: the ledger row is
 * written at ONE point per path (sync return / streaming doFinally / cache-hit replay), and this
 * gate pins that count. It also pins the V10 trace correlation: with tracing on, the row's
 * {@code trace_id} IS the serving request's traceId — "store nothing but correlate everything".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
@WithSemanticCache
class ExactlyOnceAccountingTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired UsageEventRepository usageEvents;
    @Autowired IdentityAdminService admin;

    /** Identified caller so the cache-hit path is scoped to a stable org (anon no longer caches, C-1). */
    private String rawKey;

    private static final String SYNC_RESPONSE = """
            {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"counted"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":17,"completion_tokens":5,"total_tokens":22}}""";

    /** Assembles to usage 6/4/10 via the accumulator's final-chunk usage. */
    private static final String STREAM_RESPONSE =
            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"str\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"eamed\"},\"finish_reason\":\"stop\"}],"
          + "\"usage\":{\"prompt_tokens\":6,\"completion_tokens\":4,\"total_tokens\":10}}\n\n"
          + "data: [DONE]\n\n";

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        openAiMock.resetAll();
        usageEvents.deleteAll();
        String orgName = "Accounting IT " + System.nanoTime();
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        rawKey = admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
    }

    @Test
    void syncRequestWritesExactlyOneLedgerRowWithProviderTokensAndItsTraceId() {
        stubSync();
        ResponseEntity<String> resp = chat("exactly-once sync", false);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);

        UsageEvent row = awaitRows(1).get(0);
        assertThat(row.getPromptTokens()).isEqualTo(17);      // provider-reported, not re-estimated
        assertThat(row.getCompletionTokens()).isEqualTo(5);
        assertThat(row.getTotalTokens()).isEqualTo(22);
        assertThat(row.isCacheHit()).isFalse();

        // V10: the row deep-links to its trace — the SAME traceId the request's server span has.
        String traceId = OtelTestSpanConfig.awaitSpan(
                        s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5))
                .stream().filter(s -> s.getName().startsWith("http post /v1"))
                .findFirst().orElseThrow().getTraceId();
        assertThat(row.getTraceId()).isEqualTo(traceId);

        // Exactly once means once: a second look after the async writer settles finds no extra row.
        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(1);
    }

    @Test
    void streamingRequestWritesExactlyOneLedgerRowFromTheAssembledStream() {
        stubStream();
        ResponseEntity<String> resp = chat("exactly-once streaming", true);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody()).contains("[DONE]");

        // The corpus finding: this pin used to hold only because the STUB volunteered usage the
        // gateway never requested (the DeepSeek accident). Real OpenAI reports stream usage only
        // when asked, so the request itself must carry stream_options.include_usage - otherwise
        // every real streamed response ledgers 0 tokens / $0 while this test stays green.
        openAiMock.verify(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                        urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath(
                        "$.stream_options.include_usage",
                        com.github.tomakehurst.wiremock.client.WireMock.equalTo("true"))));

        UsageEvent row = awaitRows(1).get(0);
        assertThat(row.getPromptTokens()).isEqualTo(6);
        assertThat(row.getCompletionTokens()).isEqualTo(4);
        assertThat(row.isCacheHit()).isFalse();
        assertThat(row.getTraceId()).isNotNull();             // captured on the request thread
        // The ledger's uniform latency must survive the streaming path: the write happens in
        // doFinally on a Reactor thread where RequestContextHolder is empty, so the receipt
        // timestamp must be CAPTURED on the request thread and carried - the streamTraceId
        // pattern applied to the timestamp. Half the corpus streams; a null here means the
        // bandit-run analysis cannot compare streamed and non-streamed timings.
        assertThat(row.getLatencyMs())
                .as("a streamed request's row must carry real latency, not null")
                .isNotNull()
                .isGreaterThan(0L);

        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(1);
    }

    /** A reasoning model that spends its whole max_tokens budget thinking: every delta is
     *  content-free, the final chunk carries finish_reason length and REAL usage (the measured
     *  Kimi shape: 15/40/55 on a 40-token cap). The provider billed 40 completion tokens. */
    private static final String REASONING_ONLY_STREAM =
            "data: {\"id\":\"r1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"r1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"length\"}],"
          + "\"usage\":{\"prompt_tokens\":15,\"completion_tokens\":40,\"total_tokens\":55}}\n\n"
          + "data: [DONE]\n\n";

    @Test
    void aReasoningOnlyStreamStillLedgersItsBilledTokensButIsNeverCached() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody(REASONING_ONLY_STREAM)));

        ResponseEntity<String> resp = chat("reasoning only ledger", true);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);

        // THE SPLIT (the T-6 precedent, extended): assembly-for-the-LEDGER requires only that the
        // provider reported usage - the tokens were billed whether or not any content survived to
        // the visible channel. Gating the row on content made every all-reasoning response free.
        UsageEvent row = awaitRows(1).get(0);
        assertThat(row.getPromptTokens()).isEqualTo(15);
        assertThat(row.getCompletionTokens())
                .as("the 40 tokens the model spent thinking are billed tokens")
                .isEqualTo(40);

        // Assembly-for-the-CACHE still requires content: an empty-content answer served to every
        // later identical request would be the T-6 truncation hazard in a worse costume.
        ResponseEntity<String> again = chat("reasoning only ledger", true);
        assertThat(again.getHeaders().getFirst("X-Cache"))
                .as("an empty-content assembly must never enter the cache")
                .isEqualTo("MISS");

        awaitRows(2);          // the second request ledgers too - and only once each
        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(2);
    }

    @Test
    void cacheHitWritesExactlyOneZeroCostRowPerRequest() {
        stubSync();
        chat("exactly-once hit pair", false);                  // MISS — provider row
        awaitRows(1);
        ResponseEntity<String> hit = chat("exactly-once hit pair", false);
        assertThat(hit.getHeaders().getFirst("X-Cache")).startsWith("HIT");

        List<UsageEvent> rows = awaitRows(2);                  // one per REQUEST — hit included
        UsageEvent hitRow = rows.stream().filter(UsageEvent::isCacheHit).findFirst().orElseThrow();
        assertThat(hitRow.getCostUsd()).isEqualByComparingTo(BigDecimal.ZERO);   // no provider spend

        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(2);
    }

    @Test
    void aFailedRequestWritesOneUnbilledRow() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"boom\"}}")));

        ResponseEntity<String> resp = chat("exactly-once error", false);
        // The exact status is the error contract's business (the LAST candidate's real error
        // propagates — here Ollama's 404 model_not_found, after openai/anthropic 500s). This
        // gate's invariant is the LEDGER: a failed request bills nothing.
        assertThat(resp.getStatusCode().isError())
                .as("expected an error status from an all-providers-failing request, got %s: %s",
                        resp.getStatusCode(), resp.getBody())
                .isTrue();

        // Phase A changed the SHAPE, not the invariant: a failed request now writes exactly ONE
        // row (final status, error grammar) — but it still BILLS nothing: tokens 0, cost 0.
        // Exactly-once accounting = one row, zero money; never a partial/duplicate billed write.
        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(1);
        var row = usageEvents.findAll().get(0);
        assertThat(row.getStatus()).isGreaterThanOrEqualTo(400);
        assertThat(row.getErrorType()).isNotBlank();
        assertThat(row.getTotalTokens()).isZero();
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private void stubSync() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson(SYNC_RESPONSE)));
    }

    private void stubStream() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody(STREAM_RESPONSE)));
    }

    private ResponseEntity<String> chat(String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "gpt-4o-mini",
                        "messages", List.of(Map.of("role", "user", "content", content)),
                        "stream", stream), headers), String.class);
    }

    /** The recorder is @Async — await the expected row count, then return the rows. */
    private List<UsageEvent> awaitRows(int expected) {
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(usageEvents.count()).isEqualTo(expected));
        return usageEvents.findAll();
    }

    /** A short settle window so "no EXTRA row arrives late" is actually checked. */
    private static void sleepBriefly() {
        try {
            Thread.sleep(400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
