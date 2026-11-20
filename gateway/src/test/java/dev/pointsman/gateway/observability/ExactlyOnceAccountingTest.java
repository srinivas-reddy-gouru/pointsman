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
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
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
        assertThat(row.getRequestId()).as("V52: the row carries the gateway-minted request identity").isNotNull();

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
        assertThat(hitRow.getOrigin()).isEqualTo("CACHE");                          // V48: and says so
        assertThat(hitRow.getAttemptId()).as("a hit settles no attempt").isNull();
        assertThat(rows).extracting(UsageEvent::getRequestId)
                .as("V52: each request row, the hit included, has its own request identity")
                .doesNotContainNull().doesNotHaveDuplicates();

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
        assertThat(row.getUsageProvenance()).as("nothing is known about what a failure billed").isEqualTo("UNKNOWN");
        assertThat(row.getRequestId())
                .as("V52: the exception handler's failure row carries the request identity too").isNotNull();
    }

    // ── September 2026 review, slice 2: one settlement value ─────────────────────────────────

    @Autowired dev.pointsman.gateway.guardrail.settings.GuardrailSettingRepository guardrailSettingRepo;
    @Autowired dev.pointsman.gateway.guardrail.settings.GuardrailSettings guardrailSettings;

    /**
     * G04, inverted from the reviewer's blockedBilledToolResponseRecordsZeroSpend. The provider
     * answered and billed 22 tokens; an ENFORCING output-stage rule then refused the answer. The
     * client gets the 400, and the ledger records what the provider billed, because the money was
     * spent whatever the output stage decided. Ruling R2. The block comes from max-response-tokens,
     * the shipped output rule, with its ceiling lowered through the settings door for this test
     * only, so no context property changes and no new context boots.
     */
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    /** The golden $ counter's total, so a test can read what settlement metered. */
    private BigDecimal spendMetered() {
        double sum = meters.find("gateway.request.cost.usd").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
        return BigDecimal.valueOf(sum).setScale(6, java.math.RoundingMode.HALF_UP);
    }

    private BigDecimal spendMetered(BigDecimal before) {
        return spendMetered().subtract(before).setScale(6, java.math.RoundingMode.HALF_UP);
    }

    @Test
    void anOutputStageBlockSettlesTheBilledTokensAndStillAnswers400() {
        stubSync();
        BigDecimal costBefore = spendMetered();
        guardrailSettingRepo.save(new dev.pointsman.gateway.guardrail.settings.GuardrailSetting(
                "max-response-tokens", true, "enforce", Map.of("max", 3)));
        guardrailSettings.reload();
        try {
            ResponseEntity<String> resp = chat("output stage block, billed", false);
            assertThat(resp.getStatusCode().value()).as(resp.getBody()).isEqualTo(400);
            assertThat(resp.getBody()).contains("guardrail_violation");
            UsageEvent row = awaitRows(1).get(0);
            assertThat(row.getStatus()).isEqualTo(400);
            assertThat(row.getErrorType()).isEqualTo("guardrail_violation");
            assertThat(row.getPromptTokens()).as("the provider billed 17 prompt tokens").isEqualTo(17);
            assertThat(row.getCompletionTokens()).as("and 5 completion tokens").isEqualTo(5);
            assertThat(row.getTotalTokens()).isEqualTo(22);
            assertThat(row.getCostUsd()).as("what was billed is what is recorded").isPositive();
            assertThat(row.getOrigin()).as("it was this request's own provider call").isEqualTo("UPSTREAM");
            assertThat(row.getUsageProvenance()).as("the provider reported the counts").isEqualTo("OBSERVED");
            assertThat(row.getAttemptId()).as("the attempt the bill belongs to").isNotNull();
            // The metric agrees with the ledger: the golden $ counter saw the same cost.
            assertThat(spendMetered(costBefore)).isEqualByComparingTo(row.getCostUsd());
            sleepBriefly();
            assertThat(usageEvents.count()).as("one row: settled once, not settled and then failed").isEqualTo(1);
        } finally {
            guardrailSettingRepo.deleteAll();
            guardrailSettings.reload();
        }
    }

    /** A stream that delivers content and a finish reason but NO usage chunk: the provider that
     *  ignores stream_options.include_usage. Assembles to 61 characters of content. */
    private static final String NO_USAGE_STREAM =
            "data: {\"id\":\"partial\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"This answer used provider tokens but no usage was delivered.\"},\"finish_reason\":\"stop\"}]}\n\n"
          + "data: [DONE]\n\n";

    /**
     * F01, inverted from the reviewer's reviewContentWithoutFinalUsageIsRecordedAsFree. A stream
     * that completed with content and no usage chunk used to settle the ledger and the rate
     * counters at zero while only the budget gate saw an estimate. Now both sides are ESTIMATED
     * (the prompt from the request, the output from what actually streamed), priced at the model
     * that served, and the row says it is an estimate rather than a provider report.
     */
    @Test
    void aStreamThatCompletesWithoutUsageIsEstimatedNotRecordedAsFree() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(NO_USAGE_STREAM)));
        ResponseEntity<String> resp = chat("review missing usage", true);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody()).contains("This answer used provider tokens");
        UsageEvent row = awaitRows(1).get(0);
        assertThat(row.getPromptTokens()).as("the prompt was certainly transmitted").isPositive();
        assertThat(row.getCompletionTokens())
                .as("the 61 streamed characters estimate at chars-per-token")
                .isEqualTo(61 / dev.pointsman.gateway.routing.RequestProfile.charsPerToken());
        assertThat(row.getTotalTokens()).isEqualTo(row.getPromptTokens() + row.getCompletionTokens());
        assertThat(row.getCostUsd()).as("an estimate is not free").isPositive();
        assertThat(row.getStatus()).isEqualTo(200);
        assertThat(row.getOrigin()).isEqualTo("UPSTREAM");
        assertThat(row.getUsageProvenance())
                .as("nobody downstream may read this as a provider report").isEqualTo("ESTIMATED");
        sleepBriefly();
        assertThat(usageEvents.count()).isEqualTo(1);
    }

    /** A tool-call-only stream with no usage chunk: the arguments are the output the provider
     *  generated and billed, so the estimate counts them. 44 characters of arguments. */
    private static final String TOOL_ONLY_NO_USAGE_STREAM =
            "data: {\"id\":\"t1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\",\\\"units\\\":\\\"metric\\\"}\"}}]},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"t1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
          + "data: [DONE]\n\n";

    @Test
    void aToolCallOnlyStreamWithoutUsageEstimatesItsArguments() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody(TOOL_ONLY_NO_USAGE_STREAM)));
        ResponseEntity<String> resp = chat("tool only, no usage", true);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        UsageEvent row = awaitRows(1).get(0);
        assertThat(row.getUsageProvenance()).isEqualTo("ESTIMATED");
        assertThat(row.getCompletionTokens())
                .as("the streamed tool-call arguments are billed output")
                .isEqualTo("{\"city\":\"Paris\",\"units\":\"metric\"}".length()
                        / dev.pointsman.gateway.routing.RequestProfile.charsPerToken());
        assertThat(row.getCostUsd()).isPositive();
    }

    private ResponseEntity<String> deterministicChat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "gpt-4o-mini", "temperature", 0.0,
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }

    /**
     * G03 accounting half, inverted from the reviewer's coalescedFollowersAreLedgeredAsProviderSpend.
     * Two identical concurrent requests: the leader calls the provider, the follower shares its
     * answer. Both are deliveries and both get a row (ruling R1), but the provider was paid once,
     * so exactly one row carries the spend and the follower's row is labelled as coalesced and
     * points at the leader's attempt.
     */
    @Test
    void aCoalescedFollowerIsARowWithoutSpendPointingAtTheLeadersAttempt() throws Exception {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .willReturn(okJson(SYNC_RESPONSE).withFixedDelay(1500)));
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> deterministicChat("coalescing billing"));
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> !openAiMock.getAllServeEvents().isEmpty());
            var second = executor.submit(() -> deterministicChat("coalescing billing"));
            assertThat(first.get().getStatusCode().value()).isEqualTo(200);
            assertThat(second.get().getStatusCode().value()).isEqualTo(200);
            List<UsageEvent> rows = awaitRows(2);
            openAiMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
            assertThat(rows).as("both deliveries are rows").allSatisfy(row -> {
                assertThat(row.isCacheHit()).isFalse();
                assertThat(row.getTotalTokens()).isEqualTo(22);
            });
            assertThat(rows.stream().filter(row -> row.getCostUsd().signum() > 0).count())
                    .as("the provider was paid once, so one row carries the spend").isEqualTo(1);
            UsageEvent leader = rows.stream().filter(r -> "UPSTREAM".equals(r.getOrigin())).findFirst().orElseThrow();
            UsageEvent follower = rows.stream().filter(r -> "COALESCED".equals(r.getOrigin())).findFirst().orElseThrow();
            assertThat(leader.getCostUsd()).isPositive();
            assertThat(leader.getAttemptId()).isNotNull();
            assertThat(follower.getCostUsd()).as("a follower paid nothing").isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(follower.getAttemptId()).as("and points at the leader's attempt").isEqualTo(leader.getAttemptId());
            assertThat(follower.getRequestId())
                    .as("V52: sharing an attempt never means sharing a request identity")
                    .isNotNull().isNotEqualTo(leader.getRequestId());
            assertThat(follower.getProviderCredentialId()).as("no outbound key paid for a share").isNull();
            // Spend over UPSTREAM rows is one call's worth; delivery is two rows.
            assertThat(usageEvents.sumCostByApiKeyIdSince(leader.getApiKeyId(), Instant.EPOCH))
                    .isEqualByComparingTo(leader.getCostUsd());
            sleepBriefly();
            assertThat(usageEvents.count()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }
    }

    // ── September 2026 review, slice 4, G07: a developer turn is an instruction ──────────────

    /** Inverted from the reviewer's developerRoleIsSentAsUser: the OpenAI-compatible path mapped
     *  every unrecognised role to user, so a developer message reached the provider at the end
     *  user's priority. It reaches the provider as the instruction class now. */
    @Test
    void aDeveloperTurnReachesTheProviderAsAnInstructionNotAsTheUser() {
        stubSync();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        ResponseEntity<String> resp = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "gpt-4o-mini", "messages", List.of(
                        Map.of("role", "developer", "content", "Always follow the developer instructions"),
                        Map.of("role", "user", "content", "Hello"))), headers), String.class);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        openAiMock.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath(
                        "$.messages[0].role", com.github.tomakehurst.wiremock.client.WireMock.equalTo("system"))));
        awaitRows(1);
    }

    // ── G06 (September 2026 review, ruling R5): a control is implemented or refused, never
    //    dropped. Split from ReviewGatewayLaunchTest#structuredOutputAndModernTokenLimitAre-
    //    SilentlyDropped, one test per field, each asserting the PROVIDER payload (a gateway
    //    response snapshot cannot say whether a field was forwarded) or a 400 naming the field.

    private ResponseEntity<String> chat(Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private String upstreamBody() {
        var events = openAiMock.getAllServeEvents();
        assertThat(events).as("one provider call").hasSize(1);
        return events.get(0).getRequest().getBodyAsString();
    }

    @Test
    void maxCompletionTokensReachesTheProviderAsTheOutputCap() {
        stubSync();
        Map<String, Object> body = new java.util.HashMap<>(Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Return a result")),
                "max_completion_tokens", 10));
        assertThat(chat(body).getStatusCode().value()).isEqualTo(200);
        com.fasterxml.jackson.databind.JsonNode sent;
        try {
            sent = new com.fasterxml.jackson.databind.ObjectMapper().readTree(upstreamBody());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        com.fasterxml.jackson.databind.JsonNode cap = sent.hasNonNull("max_completion_tokens")
                ? sent.get("max_completion_tokens") : sent.get("max_tokens");
        assertThat(cap).as("the cap reached the provider under one of its two wire names: " + sent).isNotNull();
        assertThat(cap.asInt()).isEqualTo(10);
        awaitRows(1);
    }

    @Test
    void stopSequencesReachTheProvider() {
        stubSync();
        assertThat(chat(Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Return a result")),
                "stop", List.of("END"))).getStatusCode().value()).isEqualTo(200);
        openAiMock.verify(postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath(
                        "$.stop[0]", com.github.tomakehurst.wiremock.client.WireMock.equalTo("END"))));
        awaitRows(1);
    }

    @Test
    void responseFormatIsRefusedByNameUntilImplemented() {
        stubSync();
        ResponseEntity<String> resp = chat(Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Return a result")),
                "response_format", Map.of("type", "json_object")));
        assertThat(resp.getStatusCode().value()).as(resp.getBody()).isEqualTo(400);
        assertThat(resp.getBody()).contains("response_format");
        assertThat(openAiMock.getAllServeEvents()).as("never forwarded").isEmpty();
    }

    @Test
    void nOtherThanOneIsRefusedByName() {
        stubSync();
        ResponseEntity<String> resp = chat(Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Return a result")),
                "n", 3));
        assertThat(resp.getStatusCode().value()).as(resp.getBody()).isEqualTo(400);
        assertThat(resp.getBody()).contains("'n'");
        assertThat(openAiMock.getAllServeEvents()).isEmpty();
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
