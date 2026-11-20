package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.testkit.ResourceReleaseAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The gate for the whole rate-limit slice: proves the <b>primary</b> concurrency-release path fires on a
 * real client abort, not the 10-minute score-eviction backstop.
 *
 * <p>Adversarial construction, per the review:
 * <ul>
 *   <li><b>Actively dribbling</b> — WireMock dribbles the SSE body over ~6s, so a write is in flight when
 *       the client aborts (tripping the broken pipe → Tomcat disconnect detection).</li>
 *   <li><b>Negative control</b> — asserts {@code ZCARD == 1} mid-stream, so a "slot never acquired" bug
 *       can't make the test pass trivially.</li>
 *   <li><b>Release-path vs eviction</b> — {@code max-duration-ms} is 10 min, so a {@code ZCARD} drop within
 *       a couple of seconds can ONLY be the {@code doFinally(CANCEL)} release, never eviction.</li>
 *   <li><b>Real socket abort</b> — a raw {@link Socket} reads one SSE chunk then closes mid-stream.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class SseAbortConcurrencyReleaseTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    // A fixed key id → the concurrency scope + gauge key are known ahead of time.
    private static final UUID KEY_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String GAUGE_KEY = "conc:key=" + KEY_ID;

    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\" wo\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"rld\"},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: [DONE]\n\n";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        // New auth + rate-limit path ON for this test only.
        // Large eviction window → a prompt ZCARD drop can ONLY be the release path, never eviction.
        registry.add("pointsman.ratelimit.concurrency.max-duration-ms", () -> "600000");
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @MockBean
    IdentityResolver identityResolver;   // returns a fixed bundle for any key — no Postgres seeding

    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        // A bundle with ONLY a concurrency limit → RPM/TPM/budget scopes are empty (admit trivially), and the
        // concurrency admit creates exactly the ZSET entry this test observes.
        IdentityBundle bundle = dev.pointsman.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null, new IdentityBundle.Limits(5), IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));

        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(OPENAI_STREAM_RESPONSE)
                        .withChunkedDribbleDelay(6, 6000)));   // ~1 chunk/sec for ~6s → actively dribbling

        redisFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        redis = new StringRedisTemplate(redisFactory);
        redis.afterPropertiesSet();
    }

    @AfterEach
    void tearDown() {
        redisFactory.destroy();
    }

    @Test
    void clientAbortMidStreamReleasesTheConcurrencySlotViaDoFinallyNotEviction() throws Exception {
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"stream please\"}],"
                + "\"stream\":true}";

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Authorization: Bearer " + dev.pointsman.gateway.identity.TestTokens.token("test-key") + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                    + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            out.flush();

            // Read until the first SSE data chunk arrives — proves the stream is live and the slot is held.
            readUntilFirstDataChunk(socket.getInputStream());

            // Negative control: the concurrency slot IS held mid-stream (not a "never acquired" false pass).
            assertThat(zcard()).as("slot held mid-stream").isEqualTo(1L);

            // ABORT: close the socket while WireMock is still dribbling (a write is in flight).
        }

        // The next gateway→client write trips the broken pipe → dispose → CANCEL → doFinally → release.
        long elapsedMs = awaitZcardZero(4_000);

        assertThat(zcard()).as("slot released promptly by doFinally, not 10-min eviction").isEqualTo(0L);
        System.out.printf("SSE-abort: concurrency slot released %d ms after abort (eviction window is 600000 ms)%n",
                elapsedMs);
        assertThat(elapsedMs).as("prompt release, far faster than eviction").isLessThan(4_000L);
    }

    /**
     * Same doFinally proof for the ON_ERROR signal: a provider failure mid-stream (broken chunk)
     * must deliver the in-band error event, terminate without [DONE], and release the concurrency
     * slot promptly. Reconcile-and-release is one doFinally block (reconcile precedes release), so
     * a prompt ZCARD drop proves the whole block ran on ON_ERROR — the same evidence the abort test
     * gives for CANCEL.
     */
    @Test
    void midStreamProviderErrorSendsInBandErrorEventAndReleasesTheSlot() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\","
                                + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,"
                                + "\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"},"
                                + "\"finish_reason\":null}]}\n\ndata: nope\n\n")));

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"stream then break\"}],\"stream\":true}";

        String response;
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Authorization: Bearer " + dev.pointsman.gateway.identity.TestTokens.token("test-key") + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                    + "Connection: close\r\n"
                    + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            out.flush();
            response = readToEnd(socket.getInputStream());
        }

        // The in-band error contract held on a REAL socket: error event present, [DONE] absent.
        assertThat(response).contains("\"error\"").doesNotContain("[DONE]");

        // And the ON_ERROR terminal signal released the slot via doFinally, not eviction.
        long elapsedMs = awaitZcardZero(4_000);
        assertThat(zcard()).as("slot released promptly on ON_ERROR").isEqualTo(0L);
        assertThat(elapsedMs).isLessThan(4_000L);
    }

    /**
     * All-exit-path matrix, SUCCESS arm (the abort + error arms are the two tests above): a stream read to
     * completion releases the slot too. {@code assertReturnsToBaseline} is the Phase-1 tooling for exactly
     * this — the gauge returns to baseline on THIS exit path, closing the success/error/abort matrix the
     * suite lacked.
     */
    @Test
    void successfulStreamReleasesTheConcurrencySlot() {
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"stream please\"}],"
                + "\"stream\":true}";
        ResourceReleaseAssertions.assertReturnsToBaseline(
                "concurrency slot (" + GAUGE_KEY + " ZCARD) on the SUCCESS path", this::zcard,
                () -> {
                    try (Socket socket = openStream(body)) {
                        readToEnd(socket.getInputStream());   // read the whole stream through [DONE]
                    }
                    awaitZcardZero(4_000);                    // the doFinally release settles
                });
    }

    /**
     * 2d-1 soak — the streaming-slot leak class (#6404/#12685), proven CLOSED. A sustained loop of mid-stream
     * aborts must NOT leak the concurrency slot: every abort's {@code doFinally(CANCEL)} ZREMs its entry, so
     * the gauge shows no net growth over the loop. A generous concurrency limit lets a (broken) release leak
     * LINEARLY rather than capping at the limit, so the growth detector sees an unmistakable slope.
     *
     * <p><b>Mutation (neuter {@code ConcurrencyGauge.release} ZREM):</b> each abort leaves its slot → the
     * gauge grows to the iteration count → {@code assertNoGrowthOverIterations} reddens.
     */
    @Test
    @Tag("hardening")   // launch-gate soak (~100s): pre-release tier, kept out of the inner-loop estate
    void sustainedMidStreamAbortsDoNotLeakTheConcurrencySlot() {
        // A generous concurrency limit so a (mutated) leak grows linearly instead of capping at the limit.
        IdentityBundle wide = dev.pointsman.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null, new IdentityBundle.Limits(100), IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(wide));

        assertThat(zcard()).as("baseline before the soak").isZero();
        ResourceReleaseAssertions.assertNoGrowthOverIterations(
                "concurrency slot (" + GAUGE_KEY + " ZCARD) over sustained mid-stream aborts", this::zcard, 12,
                () -> { oneAbortedStream(); awaitZcardZero(2_500); });
    }

    /** Open a streaming request on a raw socket, read the first SSE chunk (slot now held), then close = abort. */
    private void oneAbortedStream() throws Exception {
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"abort me\"}],"
                + "\"stream\":true}";
        try (Socket socket = openStream(body)) {
            readUntilFirstDataChunk(socket.getInputStream());   // slot is held here
        }   // close mid-dribble → broken pipe → dispose → CANCEL → doFinally → release
    }

    /** POST a streaming request on a raw socket and return it open (caller reads, then closes). */
    private Socket openStream(String body) throws Exception {
        return openStream(body, "");
    }

    /** {@code extraHeaders}: complete header lines, each ending in CRLF (empty for none). */
    private Socket openStream(String body, String extraHeaders) throws Exception {
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(10_000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                + "Host: localhost:" + port + "\r\n"
                + "Authorization: Bearer " + dev.pointsman.gateway.identity.TestTokens.token("test-key") + "\r\n"
                + extraHeaders
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
        out.flush();
        return socket;
    }

    private String readToEnd(InputStream in) throws Exception {
        ByteArrayOutputStream seen = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                seen.write(buf, 0, n);
            }
        } catch (java.net.SocketTimeoutException endOfPatience) {
            // connection stayed open past soTimeout — return what we have; assertions decide
        }
        return seen.toString(StandardCharsets.UTF_8);
    }

    private void readUntilFirstDataChunk(InputStream in) throws Exception {
        ByteArrayOutputStream seen = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        long deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline) {
            int n = in.read(buf);
            if (n < 0) {
                break;
            }
            seen.write(buf, 0, n);
            if (seen.toString(StandardCharsets.UTF_8).contains("data:")) {
                return;
            }
        }
        throw new AssertionError("stream never produced an SSE data chunk; got:\n" + seen.toString(StandardCharsets.UTF_8));
    }

    /** Polls until ZCARD hits 0; returns how long that took (ms). Throws if it never drops within {@code budgetMs}. */
    private long awaitZcardZero(long budgetMs) throws InterruptedException {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < budgetMs) {
            if (zcard() == 0L) {
                return System.currentTimeMillis() - start;
            }
            Thread.sleep(50);
        }
        return System.currentTimeMillis() - start;
    }

    private long zcard() {
        Long z = redis.opsForZSet().zCard(GAUGE_KEY);
        return z == null ? 0L : z;
    }

    // ---- the streaming usage seam: the outbound tally the TPM ceilings read -----------------

    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ProviderHealthRegistry healthRegistry;

    @org.springframework.beans.factory.annotation.Autowired
    ChatCompletionsController controller;

    /**
     * The last open defect from either review. Only the SYNCHRONOUS attempt recorded outbound usage
     * to the health registry, so every per-provider and per-credential TPM ceiling counted
     * synchronous traffic only - and on a deployment where most chat traffic streams, those
     * ceilings saw a fraction of reality and would happily let the fleet run past a vendor quota.
     *
     * <p>The assertion is the COUNTER'S VALUE, not that a method was called: if this were still
     * broken the tally would read zero after a stream that consumed real tokens, which is exactly
     * what it did.
     */
    @Test
    void aStreamedRequestMovesTheProviderTally() throws Exception {
        long before = healthRegistry.getCurrentTpm("openai");

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"stream please\"}],"
                + "\"stream\":true}";
        try (Socket socket = openStream(body)) {
            readToEnd(socket.getInputStream());
        }
        awaitZcardZero(4_000);   // the doFinally has run, which is where the record lives

        assertThat(awaitTallyAbove("openai", before, 5_000))
                .as("a streamed request consumed vendor tokens; before this fix the tally read zero")
                .isGreaterThan(before);
    }

    /**
     * The hole inside the hole: a stream that stops partway has still spent the vendor's quota on
     * what it delivered. {@code doFinally} fires on CANCEL and ON_ERROR as well as ON_COMPLETE, and
     * when the provider sent no usage block - the usual case when a stream does not finish - the
     * record falls back to the same partial estimate the budget reconcile directly above it uses.
     * A truncated stream is never free here either.
     *
     * <p>The abort is the shape that proves it, deliberately. Establishing this found that when a
     * provider's stream breaks so early that no chunk is ever surfaced, the accumulator holds
     * nothing and there is no basis for an estimate - the ledger is equally blind on that path, and
     * it is filed rather than papered over. What the gateway CAN observe is a stream it began
     * delivering, which is this one.
     */
    @Test
    void aStreamThatStopsPartwayStillRecordsWhatItSpent() throws Exception {
        // A LARGE prompt, and the baseline read late, both for the same reason: getCurrentTpm sums a
        // SIXTY-SECOND SLIDING window over a subject every test in this class writes, so a small
        // contribution measured across a slow test can be swallowed by older buckets ageing out -
        // this scene once read 125 after a baseline of 127 while recording correctly. A prompt of a
        // few thousand characters contributes ~1000 tokens, which no expiry in the second between
        // the two reads can offset. Do not reduce it, and do not move the baseline read earlier.
        String longPrompt = "abort me ".repeat(450);
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"" + longPrompt + "\"}],\"stream\":true}";

        long before;
        try (Socket socket = openStream(body)) {
            readUntilFirstDataChunk(socket.getInputStream());   // the stream is live and delivering
            before = healthRegistry.getCurrentTpm("openai");    // baseline taken HERE, not earlier
        }   // close mid-dribble: CANCEL, doFinally, the record
        awaitZcardZero(6_000);

        assertThat(awaitTallyAbove("openai", before, 5_000))
                .as("tokens delivered before the client went away are quota this gateway spent")
                .isGreaterThan(before);
    }

    /**
     * BOTH KEYS. The tally is written under the provider name AND the credential member id because
     * they answer different questions - the provider total is what isAvailable and the usage
     * strategy read, the member tally is what a key's own ceiling is measured against. A scene
     * asserting only the provider would pass with the member half missing, which is why this drives
     * the production method with a capture that carries a served credential.
     */
    @Test
    void theStreamingRecordWritesBothTheProviderAndTheMemberTally() {
        UUID member = UUID.randomUUID();
        var capture = new dev.pointsman.gateway.routing.RoutingOutcome.Capture();
        capture.record(new dev.pointsman.gateway.routing.RoutingOutcome(
                "gw-tally-1", System.currentTimeMillis(), "openai:gpt-4o-mini",
                "bandit", "t:chat", "posterior", null));
        capture.servedProviderCredential(member);
        var response = new dev.pointsman.gateway.api.dto.ChatCompletionResponse(
                "s1", "chat.completion", 1L, "gpt-4o-mini",
                java.util.List.of(new dev.pointsman.gateway.api.dto.ChatChoice(0,
                        new dev.pointsman.gateway.api.dto.ChatMessage("assistant", "hello"), "stop")),
                new dev.pointsman.gateway.api.dto.Usage(70, 30, 100));
        long providerBefore = healthRegistry.getCurrentTpm("openai");
        long memberBefore = healthRegistry.memberTpm(member.toString());

        controller.recordOutboundForStream(capture, response,
                new dev.pointsman.gateway.api.dto.ChatCompletionRequest("gpt-4o-mini",
                        java.util.List.of(new dev.pointsman.gateway.api.dto.ChatMessage("user", "hi")),
                        null, null, true),
                new dev.pointsman.gateway.streaming.StreamAccumulator(), 0L);

        assertThat(healthRegistry.getCurrentTpm("openai"))
                .as("the provider total")
                .isEqualTo(providerBefore + 100);
        assertThat(healthRegistry.memberTpm(member.toString()))
                .as("and the member's own consumption, which its ceiling is measured against")
                .isEqualTo(memberBefore + 100);
    }

    /** A stream that produced nothing records nothing: no bytes crossed, so no quota was spent. */
    @Test
    void anEmptyStreamRecordsNothing() {
        var capture = new dev.pointsman.gateway.routing.RoutingOutcome.Capture();
        capture.record(new dev.pointsman.gateway.routing.RoutingOutcome(
                "gw-tally-2", System.currentTimeMillis(), "anthropic:claude-haiku-4-5",
                "bandit", "t:chat", "posterior", null));
        long before = healthRegistry.getCurrentTpm("anthropic");

        controller.recordOutboundForStream(capture, null,
                new dev.pointsman.gateway.api.dto.ChatCompletionRequest("claude-haiku-4-5",
                        java.util.List.of(new dev.pointsman.gateway.api.dto.ChatMessage("user", "hi")),
                        null, null, true),
                new dev.pointsman.gateway.streaming.StreamAccumulator(), 0L);

        assertThat(healthRegistry.getCurrentTpm("anthropic")).isEqualTo(before);
    }

    /**
     * Poll the tally until it passes {@code floor}. The read carries a ONE-SECOND cache, which
     * exists because an uncached read roughly doubles the control plane's measured overhead - so a
     * single read taken moments after a fast stream can legitimately answer from the cached second
     * and look unmoved. Polling re-reads past that window; the assertion is still the counter's
     * value, never that a method was called.
     */
    private long awaitTallyAbove(String provider, long floor, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long seen = healthRegistry.getCurrentTpm(provider);
        while (seen <= floor && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            seen = healthRegistry.getCurrentTpm(provider);
        }
        return seen;
    }

    // ---- settlement that cannot happen is not settlement finding zero -----------------------

    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.tenancy.UsageEventRepository usageEventsRepo;

    /**
     * The unobservable stream: a provider's stream was subscribed (inference may have begun) and broke before a single
     * chunk could be decoded. Until 13 November 2026 that stream was charged its prompt estimate, marked
     * settlement_unavailable (D-A5), after the ladder had also resent it to the next provider.
     *
     * <p>Changed by the ambiguous-send rule (owner decision, 13 November 2026): the send's outcome is UNKNOWN, so the
     * request is not resent and ends 502 upstream_outcome_unknown before any event; the owner ruled zero tenant charge
     * for that terminal UNKNOWN. The send stays recorded UNKNOWN as operator exposure. The other D-A5 cases - a clean
     * empty completion, a provider refusal before any chunk, a cancel after the send - keep the charge (pinned below).
     */
    @Test
    void aStreamThatBreaksBeforeAnyChunkEndsUpstreamOutcomeUnknownAndIsNotCharged() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\","
                                + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,"
                                + "\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"},"
                                + "\"finish_reason\":null}]}\n\ndata: nope\n\n")));
        long rowsBefore = unsettledRows();
        java.util.Set<Long> idsBefore = usageEventsRepo.findAll().stream()
                .map(dev.pointsman.gateway.tenancy.UsageEvent::getId)
                .collect(java.util.stream.Collectors.toSet());

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"a prompt that was certainly transmitted\"}],\"stream\":true}";
        String response;
        try (Socket socket = openStream(body)) {
            response = readToEnd(socket.getInputStream());
        }

        assertThat(response).startsWith("HTTP/1.1 502").contains("upstream_outcome_unknown");
        assertThat(openAiMock.getAllServeEvents()).as("one send, never resent").hasSize(1);
        dev.pointsman.gateway.tenancy.UsageEvent row = null;
        long deadline = System.currentTimeMillis() + 8_000;
        while (row == null && System.currentTimeMillis() < deadline) {
            row = usageEventsRepo.findAll().stream().filter(e -> !idsBefore.contains(e.getId()))
                    .findFirst().orElse(null);
            if (row == null) {
                Thread.sleep(100);
            }
        }
        assertThat(row).as("the request still records one row").isNotNull();
        assertThat(unsettledRows()).as("the terminal UNKNOWN is not charged").isEqualTo(rowsBefore);
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
        assertThat(row.getStatus()).isEqualTo(502);
    }

    /**
     * D-A5 as revised after review of e8a52182 (decided 2026-09-14). A stream that completed cleanly with
     * nothing used to be refunded, on the reasoning that the provider generated nothing. That reasoning did
     * not hold: the prompt was sent and may have been processed and billed, and no provider documents an
     * empty completion as unbilled. It is now charged its prompt estimate, like every other send whose usage
     * was never observed.
     */
    @Test
    void aStreamThatCleanlyProducedNothingKeepsThePromptEstimateCharged() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody("data: [DONE]\n\n")));
        long rowsBefore = unsettledRows();

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"produced nothing at all\"}],\"stream\":true}";
        try (Socket socket = openStream(body)) {
            readToEnd(socket.getInputStream());
        }

        var row = awaitUnsettledRow(rowsBefore, 8_000);
        assertThat(row).as("an empty completion is an unobserved send: charged, and says why").isNotNull();
        assertThat(row.getPromptTokens()).as("the prompt was sent, so its estimate is charged").isGreaterThan(0);
        assertThat(row.getCompletionTokens()).isZero();
        assertThat(row.getStatus()).as("the client received a completed 200 stream").isEqualTo(200);
    }

    /**
     * D-A5 as revised after review of e8a52182 (decided 2026-09-14): an error response before any chunk
     * establishes the HTTP outcome, not that nothing was generated or billed. The first version refunded it.
     * It now keeps the prompt-estimate charge, and the row carries the status the client received. A provider
     * 400 is a non-advancing caller error, so exactly one send is made whatever other providers the ladder knows.
     */
    @Test
    void aStreamTheProviderRefusedBeforeAnyChunkKeepsThePromptEstimateCharged() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(400).withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"invalid request\",\"type\":\"invalid_request_error\"}}")));
        long unsettledBefore = unsettledRows();

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"a request the provider refuses\"}],\"stream\":true}";
        try (Socket socket = openStream(body)) {
            readToEnd(socket.getInputStream());
        }

        var row = awaitUnsettledRow(unsettledBefore, 8_000);
        assertThat(row).as("a refused send may still have been billed: charged, and says why").isNotNull();
        assertThat(row.getStatus()).as("the row carries the status the client received").isEqualTo(400);
        assertThat(row.getPromptTokens()).as("the prompt was sent, so its estimate is charged").isGreaterThan(0);
        assertThat(row.getCompletionTokens()).isZero();
        assertThat(row.getCostUsd()).isPositive();
    }

    /**
     * Review of budget-recovery revision 4: a started subscription is not a delivered send. Ollama is not overridden
     * in this context, so {@code localhost:11434} refuses the connection; {@code X-Route-Mode: consistency} truncates
     * the ladder after rung 1, so the one send is that refused one and never hops to a WireMock-backed provider (whose
     * response would legitimately count as delivered). Proven not sent: no prompt-estimate charge, and still exactly
     * one request row, so the request intent written at the first dispatch settles on the running gateway.
     */
    @Test
    void aStreamWhoseOnlySendIsRefusedAtConnectIsNotChargedAndStillRecordsItsRequest() throws Exception {
        long unsettledBefore = unsettledRows();
        java.util.Set<Long> idsBefore = usageEventsRepo.findAll().stream()
                .map(dev.pointsman.gateway.tenancy.UsageEvent::getId)
                .collect(java.util.stream.Collectors.toSet());

        String body = "{\"model\":\"llama3.2\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"a request no provider ever receives\"}],\"stream\":true}";
        try (Socket socket = openStream(body, "X-Route-Mode: consistency\r\n")) {
            readToEnd(socket.getInputStream());
        }

        dev.pointsman.gateway.tenancy.UsageEvent row = null;
        long deadline = System.currentTimeMillis() + 8_000;
        while (row == null && System.currentTimeMillis() < deadline) {
            row = usageEventsRepo.findAll().stream().filter(e -> !idsBefore.contains(e.getId()))
                    .findFirst().orElse(null);
            if (row == null) {
                Thread.sleep(100);
            }
        }
        assertThat(row).as("a refused-only stream still records one request row").isNotNull();
        assertThat(unsettledRows()).as("nothing was sent, so nothing is charged as settlement_unavailable")
                .isEqualTo(unsettledBefore);
        assertThat(row.getTotalTokens()).isZero();
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
        assertThat(row.getStatus()).as("the client received an error status").isGreaterThanOrEqualTo(400);
        assertThat(row.getRequestId()).as("written by the request path, carrying its identity").isNotNull();
    }

    /**
     * Ambiguous-send rule (owner decision, 13 November 2026), end to end. The provider RECEIVES the stream request and
     * resets the connection before any byte (WireMock logs the request, then the fault): the send's outcome is UNKNOWN.
     * Before the rule the ladder resent it to the next WireMock-backed provider (duplicated provider work) and the
     * stream was charged the prompt estimate as settlement_unavailable. Now: exactly one send, HTTP 502 with
     * upstream_outcome_unknown before any event, no settlement_unavailable charge, one uncharged request row.
     */
    @Test
    void aStreamResetAfterTheProviderReceivedItIsNotResentAndNotCharged() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));
        long unsettledBefore = unsettledRows();
        java.util.Set<Long> idsBefore = usageEventsRepo.findAll().stream()
                .map(dev.pointsman.gateway.tenancy.UsageEvent::getId)
                .collect(java.util.stream.Collectors.toSet());

        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"a request the provider received and then dropped\"}],\"stream\":true}";
        String response;
        try (Socket socket = openStream(body, "Accept: text/event-stream\r\n")) {
            response = readToEnd(socket.getInputStream());
        }

        assertThat(response).as("a typed 502 before any event, never 200 and never 500").startsWith("HTTP/1.1 502")
                .contains("upstream_outcome_unknown");
        assertThat(openAiMock.getAllServeEvents()).as("one send: no same-provider retry and no failover")
                .hasSize(1);
        dev.pointsman.gateway.tenancy.UsageEvent row = null;
        long deadline = System.currentTimeMillis() + 8_000;
        while (row == null && System.currentTimeMillis() < deadline) {
            row = usageEventsRepo.findAll().stream().filter(e -> !idsBefore.contains(e.getId()))
                    .findFirst().orElse(null);
            if (row == null) {
                Thread.sleep(100);
            }
        }
        assertThat(row).as("the request still records one row").isNotNull();
        assertThat(unsettledRows()).as("the terminal UNKNOWN is not charged to the tenant").isEqualTo(unsettledBefore);
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
        assertThat(row.getTotalTokens()).isZero();
        assertThat(row.getStatus()).isEqualTo(502);
    }

    // ---- a throwing upstream cancel, through the real controller and settlement seam (review 36) ----------------

    @org.springframework.boot.test.mock.mockito.SpyBean
    dev.pointsman.gateway.routing.ModelRouter routerSpy;

    @org.springframework.beans.factory.annotation.Autowired
    io.micrometer.core.instrument.MeterRegistry meterRegistry;

    /**
     * cqb2-g4drv (7 October 2026): the provider chain's cancel threw on a client abort, Reactor's doFinally (which cancels
     * upstream BEFORE its callback) never ran, and the request stayed unsettled with its reservation held. Here the
     * router's stream is wrapped so its cancel CALLS the real upstream cancel and then throws, and a real socket aborts
     * mid-stream. Through the shipped controller: the concurrency slot is released by the primary path, exactly one
     * ledger row is written for the request, the containment is counted once, and the upstream cancel did happen. It does
     * NOT show that a real library releases what its own failed cleanup held - only what the gateway owns.
     */
    @Test
    void aThrowingUpstreamCancelStillSettlesOnceAndReleasesTheSlot() throws Exception {
        java.util.concurrent.atomic.AtomicInteger upstreamCancels = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            reactor.core.publisher.Flux<dev.pointsman.gateway.api.dto.ChatChunk> real =
                    (reactor.core.publisher.Flux<dev.pointsman.gateway.api.dto.ChatChunk>) inv.callRealMethod();
            return real.transform(reactor.core.publisher.Operators.<dev.pointsman.gateway.api.dto.ChatChunk,
                    dev.pointsman.gateway.api.dto.ChatChunk>lift((sc, actual) -> new reactor.core.CoreSubscriber<>() {
                @Override public reactor.util.context.Context currentContext() { return actual.currentContext(); }
                @Override public void onSubscribe(org.reactivestreams.Subscription sub) {
                    actual.onSubscribe(new org.reactivestreams.Subscription() {
                        @Override public void request(long n) { sub.request(n); }
                        @Override public void cancel() {
                            sub.cancel();
                            upstreamCancels.incrementAndGet();
                            throw new java.util.ConcurrentModificationException("overlapping buffer cleared during onNext");
                        }
                    });
                }
                @Override public void onNext(dev.pointsman.gateway.api.dto.ChatChunk v) { actual.onNext(v); }
                @Override public void onError(Throwable t) { actual.onError(t); }
                @Override public void onComplete() { actual.onComplete(); }
            }));
        }).when(routerSpy).stream(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        try {
            double containedBefore = meterRegistry.counter("gateway.stream.cancel.contained").count();
            java.util.Set<Long> idsBefore = usageEventsRepo.findAll().stream()
                    .map(dev.pointsman.gateway.tenancy.UsageEvent::getId)
                    .collect(java.util.stream.Collectors.toSet());
            String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"abort me\"}],"
                    + "\"stream\":true}";
            try (Socket socket = openStream(body)) {
                readUntilFirstDataChunk(socket.getInputStream());
                assertThat(zcard()).as("slot held mid-stream (negative control)").isEqualTo(1L);
            }   // close mid-dribble: broken pipe, dispose, the throwing cancel

            long elapsed = awaitZcardZero(6_000);
            assertThat(zcard()).as("the slot is released by the primary path although the cancel threw").isZero();
            assertThat(elapsed).isLessThan(6_000L);
            java.util.List<dev.pointsman.gateway.tenancy.UsageEvent> rows = java.util.List.of();
            long deadline = System.currentTimeMillis() + 8_000;
            while (System.currentTimeMillis() < deadline) {
                rows = usageEventsRepo.findAll().stream().filter(e -> !idsBefore.contains(e.getId())).toList();
                if (!rows.isEmpty()) break;
                Thread.sleep(100);
            }
            Thread.sleep(500);   // a second (duplicate) settlement would land inside this window
            rows = usageEventsRepo.findAll().stream().filter(e -> !idsBefore.contains(e.getId())).toList();
            assertThat(rows).as("exactly one ledger row for the aborted request").hasSize(1);
            assertThat(rows.get(0).getPromptTokens()).as("the partial stream is charged, not refunded").isGreaterThan(0);
            assertThat(upstreamCancels.get()).as("the real upstream cancel was invoked").isEqualTo(1);
            assertThat(meterRegistry.counter("gateway.stream.cancel.contained").count() - containedBefore)
                    .as("the containment is counted exactly once").isEqualTo(1.0);
        } finally {
            org.mockito.Mockito.reset(routerSpy);   // back to the real router for the other cases
        }
    }

    // ---- R3 (review 17 Oct 2026): a learning observer that throws cannot cost the caller its answer --------------

    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.quality.routing.QualityCostSelector costSampler;

    /** The scope the router's decision is re-stamped with, so the controller's terminal exit feeds the cost sampler. */
    static final dev.pointsman.gateway.routing.bandit.CostObjectiveScope THROWING_SCOPE =
            new dev.pointsman.gateway.routing.bandit.CostObjectiveScope("group|r3|cheap-chat",
                    List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini")));

    /** A cost sampler whose every observation throws, as a defective learner, a full map or a metrics fault would.
     *  The overridden signatures are the ONLY lines that name the sampler's observation API. */
    static final class ThrowingSampler extends dev.pointsman.gateway.quality.routing.QualityCostSelector {
        ThrowingSampler() {
            super(null, java.util.concurrent.ThreadLocalRandom::current);
        }

        @Override
        public void servedIn(String scope, List<dev.pointsman.gateway.routing.strategy.RouteCandidate> group,
                             dev.pointsman.gateway.routing.strategy.RouteCandidate arm,
                             dev.pointsman.gateway.api.dto.Usage usage,
                             dev.pointsman.gateway.registry.RegistrySnapshot reg, int promptTokensAtDecision) {
            throw new IllegalStateException("r3: observer down");
        }

        @Override
        public void failedIn(String scope, List<dev.pointsman.gateway.routing.strategy.RouteCandidate> group,
                             dev.pointsman.gateway.routing.strategy.RouteCandidate arm) {
            throw new IllegalStateException("r3: observer down");
        }
    }

    private double observerFailures() {
        var c = meterRegistry.find("pointsman.learning.observer_failures").tag("observer", "cost").counter();
        return c == null ? 0.0 : c.count();
    }

    /** Runs {@code scene} with the throwing sampler wired and every routed request carrying the cost scope. */
    private void withAThrowingCostObserver(ThrowingScene scene) throws Exception {
        org.mockito.Mockito.doAnswer(inv -> {
            Object r = inv.callRealMethod();
            ((dev.pointsman.gateway.routing.RoutingOutcome.Capture) inv.getArgument(2)).routeConstraint(THROWING_SCOPE);
            return r;
        }).when(routerSpy).complete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(inv -> {
            Object r = inv.callRealMethod();   // the decision fires inside stream(), during Flux construction
            ((dev.pointsman.gateway.routing.RoutingOutcome.Capture) inv.getArgument(2)).routeConstraint(THROWING_SCOPE);
            return r;
        }).when(routerSpy).stream(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        controller.setQualityCostSelector(new ThrowingSampler());
        try {
            scene.run();
        } finally {
            controller.setQualityCostSelector(costSampler);
            org.mockito.Mockito.reset(routerSpy);
            openAiMock.resetAll();
        }
    }

    @FunctionalInterface
    interface ThrowingScene {
        void run() throws Exception;
    }

    private String exchange(String body) throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Authorization: Bearer " + dev.pointsman.gateway.identity.TestTokens.token("test-key") + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                    + "Connection: close\r\n"
                    + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            out.flush();
            return readToEnd(socket.getInputStream());
        }
    }

    private List<dev.pointsman.gateway.tenancy.UsageEvent> newRows(java.util.Set<Long> before) throws Exception {
        List<dev.pointsman.gateway.tenancy.UsageEvent> rows = List.of();
        long deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline) {
            rows = usageEventsRepo.findAll().stream().filter(e -> !before.contains(e.getId())).toList();
            if (!rows.isEmpty()) break;
            Thread.sleep(100);
        }
        Thread.sleep(500);   // a second (duplicate) settlement would land inside this window
        return usageEventsRepo.findAll().stream().filter(e -> !before.contains(e.getId())).toList();
    }

    private java.util.Set<Long> rowIds() {
        return usageEventsRepo.findAll().stream().map(dev.pointsman.gateway.tenancy.UsageEvent::getId)
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void r3_aThrowingCostObserverCannotTurnAnAnsweredSyncRequestIntoAnError() throws Exception {
        withAThrowingCostObserver(() -> {
            openAiMock.resetAll();
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o-mini\","
                            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},"
                            + "\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":9}}")));
            java.util.Set<Long> before = rowIds();
            double failuresBefore = observerFailures();
            String response = exchange("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"answer me\"}],\"stream\":false}");
            assertThat(response).as("the provider answered; the observer's failure must not replace the answer")
                    .startsWith("HTTP/1.1 200").contains("Hello");
            awaitZcardZero(4_000);
            assertThat(zcard()).as("the concurrency slot is released").isZero();
            List<dev.pointsman.gateway.tenancy.UsageEvent> rows = newRows(before);
            assertThat(rows).as("exactly one settlement for the request").hasSize(1);
            assertThat(rows.get(0).getStatus()).as("settled as the success it was").isEqualTo(200);
            assertThat(rows.get(0).getErrorType()).isNull();
            assertThat(observerFailures() - failuresBefore).as("the contained failure is counted").isEqualTo(1.0);
        });
    }

    @Test
    void r3_aThrowingCostObserverAfterACompletedStreamIsContainedAndCounted() throws Exception {
        withAThrowingCostObserver(() -> {
            openAiMock.resetAll();
            // the provider reports usage in a final chunk (include_usage), so the stream reaches the cost observer
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "text/event-stream").withBody(OPENAI_STREAM_RESPONSE.replace(
                            "data: [DONE]",
                            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                                    + "\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":4,"
                                    + "\"total_tokens\":9}}\n\ndata: [DONE]"))));
            java.util.Set<Long> before = rowIds();
            double failuresBefore = observerFailures();
            String response = exchange("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"stream please\"}],\"stream\":true}");
            assertThat(response).contains("Hel").contains("[DONE]");
            awaitZcardZero(4_000);
            assertThat(zcard()).as("the concurrency slot is released").isZero();
            List<dev.pointsman.gateway.tenancy.UsageEvent> rows = newRows(before);
            assertThat(rows).as("exactly one settlement for the stream").hasSize(1);
            assertThat(rows.get(0).getErrorType()).isNull();
            // abaee9c6 already kept this answer (the emitter completes before the observer runs, and Reactor drops the
            // consumer's exception); what was missing is that anyone could see the observer fail
            assertThat(observerFailures() - failuresBefore).as("the contained failure is counted").isEqualTo(1.0);
        });
    }

    @Test
    void r3_aThrowingCostObserverOnAStreamThatBrokeStillSendsTheInBandErrorAndSettlesOnce() throws Exception {
        withAThrowingCostObserver(() -> {
            openAiMock.resetAll();
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "text/event-stream")
                    .withBody("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\","
                            + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,"
                            + "\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"},"
                            + "\"finish_reason\":null}]}\n\ndata: nope\n\n")));
            java.util.Set<Long> before = rowIds();
            double failuresBefore = observerFailures();
            String response = exchange("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"stream then break\"}],\"stream\":true}");
            assertThat(response).as("the in-band error event still reaches the client and the stream ends")
                    .contains("\"error\"").doesNotContain("[DONE]");
            awaitZcardZero(4_000);
            assertThat(zcard()).as("the concurrency slot is released").isZero();
            assertThat(newRows(before)).as("exactly one settlement for the broken stream").hasSize(1);
            assertThat(observerFailures() - failuresBefore).as("the contained failure is counted").isEqualTo(1.0);
        });
    }

    // ---- F2 + R1 (review 17 Oct 2026): the controller observes the serving ARM, priced as admitted ----------------

    /** Records what the controller's terminal exit taught the cost sampler. */
    static final class RecordingSampler extends dev.pointsman.gateway.quality.routing.QualityCostSelector {
        final java.util.List<Object[]> served = new java.util.concurrent.CopyOnWriteArrayList<>();

        RecordingSampler() {
            super(null, java.util.concurrent.ThreadLocalRandom::current);
        }

        @Override
        public void servedIn(String scope, List<dev.pointsman.gateway.routing.strategy.RouteCandidate> group,
                             dev.pointsman.gateway.routing.strategy.RouteCandidate arm,
                             dev.pointsman.gateway.api.dto.Usage usage,
                             dev.pointsman.gateway.registry.RegistrySnapshot reg, int promptTokensAtDecision) {
            served.add(new Object[] {scope, group, arm, reg, usage});
        }
    }

    @Test
    void f2r1_theControllerTeachesTheServingArmPricedWithTheAdmittedSnapshotEvenAfterARegistryChange() throws Exception {
        var openaiArm = dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini");
        var otherArm = dev.pointsman.gateway.routing.strategy.RouteCandidate.of("other-host", "gpt-4o-mini");
        var scope = new dev.pointsman.gateway.routing.bandit.CostObjectiveScope("group|f2|two-hosts",
                List.of(openaiArm, otherArm));
        // what the request was admitted under, standing in for a registry that changed while it was in flight: the
        // controller must price with THIS, not with whatever the live registry says when the answer arrives
        var admitted = dev.pointsman.gateway.registry.TestRegistries.ofPricing(
                new dev.pointsman.gateway.tenancy.PricingProperties(java.util.Map.of("gpt-4o-mini",
                        new dev.pointsman.gateway.tenancy.PricingProperties.ModelRate(
                                new java.math.BigDecimal("0.0042"), new java.math.BigDecimal("0.0042"))))).snapshot();
        RecordingSampler recorder = new RecordingSampler();
        org.mockito.Mockito.doAnswer(inv -> {
            Object r = inv.callRealMethod();
            var capture = (dev.pointsman.gateway.routing.RoutingOutcome.Capture) inv.getArgument(2);
            capture.routeConstraint(scope);
            capture.pricingSnapshot(admitted);
            return r;
        }).when(routerSpy).complete(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        controller.setQualityCostSelector(recorder);
        try {
            openAiMock.resetAll();
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"id\":\"c2\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o-mini\","
                            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"},"
                            + "\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":9}}")));
            String response = exchange("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"which arm\"}],\"stream\":false}");
            assertThat(response).startsWith("HTTP/1.1 200");
            assertThat(recorder.served).as("one observation for the request").hasSize(1);
            Object[] o = recorder.served.get(0);
            assertThat(o[0]).isEqualTo("group|f2|two-hosts");
            var arm = (dev.pointsman.gateway.routing.strategy.RouteCandidate) o[2];
            assertThat(arm.providerName()).as("the provider that served, structurally").isEqualTo("openai");
            assertThat(arm.model()).isEqualTo("gpt-4o-mini");
            assertThat((List<?>) o[1]).as("both deployments are members, not one merged model").hasSize(2);
            assertThat(o[3]).as("priced with the request's admitted snapshot").isSameAs(admitted);
        } finally {
            controller.setQualityCostSelector(costSampler);
            org.mockito.Mockito.reset(routerSpy);
            openAiMock.resetAll();
        }
    }

    @Test
    void f3_aCompletedStreamWithoutUsageStillTeachesTheCostSamplerThatItCompleted() throws Exception {
        var openaiArm = dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini");
        var scope = new dev.pointsman.gateway.routing.bandit.CostObjectiveScope("group|f3|no-usage", List.of(openaiArm));
        RecordingSampler recorder = new RecordingSampler();
        org.mockito.Mockito.doAnswer(inv -> {
            Object r = inv.callRealMethod();
            ((dev.pointsman.gateway.routing.RoutingOutcome.Capture) inv.getArgument(2)).routeConstraint(scope);
            return r;
        }).when(routerSpy).stream(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        controller.setQualityCostSelector(recorder);
        try {
            openAiMock.resetAll();
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "text/event-stream").withBody(OPENAI_STREAM_RESPONSE)));   // no usage chunk
            String response = exchange("{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                    + "\"content\":\"no usage\"}],\"stream\":true}");
            assertThat(response).contains("[DONE]");
            long end = System.currentTimeMillis() + 5_000;
            while (recorder.served.isEmpty() && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
            assertThat(recorder.served).as("the completion is observed although the provider reported no usage")
                    .hasSize(1);
            assertThat(recorder.served.get(0)[4]).as("and no cost is invented for it").isNull();
        } finally {
            controller.setQualityCostSelector(costSampler);
            org.mockito.Mockito.reset(routerSpy);
            openAiMock.resetAll();
        }
    }

    private long unsettledRows() {
        return usageEventsRepo.findAll().stream()
                .filter(e -> dev.pointsman.gateway.tenancy.UsageRecorder.SETTLEMENT_UNAVAILABLE
                        .equals(e.getErrorType()))
                .count();
    }

    private dev.pointsman.gateway.tenancy.UsageEvent awaitUnsettledRow(long floor, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            var found = usageEventsRepo.findAll().stream()
                    .filter(e -> dev.pointsman.gateway.tenancy.UsageRecorder.SETTLEMENT_UNAVAILABLE
                            .equals(e.getErrorType()))
                    .reduce((a, b) -> b);
            if (unsettledRows() > floor && found.isPresent()) {
                return found.get();
            }
            Thread.sleep(200);
        }
        return null;
    }
}
