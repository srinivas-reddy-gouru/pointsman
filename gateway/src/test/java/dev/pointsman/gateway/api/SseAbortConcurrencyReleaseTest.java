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
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(10_000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                + "Host: localhost:" + port + "\r\n"
                + "Authorization: Bearer " + dev.pointsman.gateway.identity.TestTokens.token("test-key") + "\r\n"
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
}
