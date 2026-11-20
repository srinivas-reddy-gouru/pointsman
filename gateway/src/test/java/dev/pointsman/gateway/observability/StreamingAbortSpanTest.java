package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * No leaked scopes on stream abort: the provider span (Spring AI's stream observation) must CLOSE
 * when the emitter aborts mid-stream — the CANCEL leg of the same three-signal discipline
 * (ON_COMPLETE / ON_ERROR / CANCEL) that {@code doFinally} enforces for the rate-limit lease. A
 * span that only closes on natural completion would LEAK on every abandoned stream, and abandoned
 * streams are routine.
 *
 * <p>Mechanism: the SSE timeout is dropped to 1.5s while WireMock dribbles the body over ~12s. At
 * timeout the emitter fires {@code onTimeout} → {@code subscription.dispose()} → CANCEL propagates
 * into Spring AI's flux — the exact terminal path a client abort takes (the emitter callbacks are
 * the shared entry; a raw socket abort was tried first but macOS only surfaces the broken pipe on
 * the LAST flush, ~5.3s late, making client-side timing unusable as a signal). The proof that
 * CANCEL closed the span is arithmetic: its lifetime is far under the stub's full dribble.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
@TestPropertySource(properties = "pointsman.streaming.sse-timeout-ms=3000")
class StreamingAbortSpanTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /** Natural completion ~14s — far after the 3s timeout-driven cancel. */
    private static final long DRIBBLE_MS = 14_000;
    private static final int DRIBBLE_CHUNKS = 20;

    /**
     * Body engineered for the dribble: the FIRST SSE frame is tiny, so it fits inside the first
     * ~1/20th dribble segment and reaches the client well before the 3s timeout; the later frames
     * are large padding, so the stream still has many seconds of natural life left when the
     * timeout cancels it.
     */
    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"x\"},\"finish_reason\":null}]}\n\n"
          + ("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + "y".repeat(800) + "\"},\"finish_reason\":null}]}\n\n").repeat(4)
          + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
          + "data: [DONE]\n\n";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort int port;

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(
                aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(OPENAI_STREAM_RESPONSE)
                        .withChunkedDribbleDelay(DRIBBLE_CHUNKS, (int) DRIBBLE_MS)));
    }

    @Test
    void streamAbortClosesTheProviderSpanViaCancelNotLeak() throws Exception {
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"stream to be abandoned\"}],\"stream\":true}";

        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                    + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            out.flush();
            // Hold the connection open, blind: the 3s SSE timeout fires the abort server-side.
            // (Reading for the first chunk was tried and is racy — WireMock's dribble pacing vs
            // the async timeout; the span-lifetime window below is the actual proof.)
            Thread.sleep(4_500);
        }

        // The provider span must FINISH (arrive in the exporter) promptly after the ~1.5s abort —
        // NOT at the stub's ~12s natural completion.
        List<SpanData> spans = OtelTestSpanConfig.awaitSpan(
                s -> s.getAttributes().get(AttributeKey.stringKey("gen_ai.operation.name")) != null,
                Duration.ofSeconds(8));

        SpanData provider = spans.stream()
                .filter(s -> s.getAttributes().get(AttributeKey.stringKey("gen_ai.operation.name")) != null)
                .findFirst().orElseThrow();

        long spanLifetimeMs = (provider.getEndEpochNanos() - provider.getStartEpochNanos()) / 1_000_000;
        // The window IS the proof: alive long enough that the stream was genuinely in flight
        // (≥ ~2s of a 14s dribble), closed far before natural completion — only CANCEL does that.
        assertThat(spanLifetimeMs)
                .as("span lifetime (%d ms): must show a LIVE stream (≥2s) cancelled well before "
                        + "the stub's natural completion (~%d ms)", spanLifetimeMs, DRIBBLE_MS)
                .isBetween(2_000L, 8_000L);
        System.out.printf("abort-span: provider span closed by CANCEL after %d ms "
                + "(natural completion would have needed ~%d ms)%n", spanLifetimeMs, DRIBBLE_MS);
    }
}
