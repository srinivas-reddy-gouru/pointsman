package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Store nothing / redacted by default": prompt and completion content appear on NO signal unless
 * {@code pointsman.observability.otel.capture-content=true} — and when they do, they are BYTE-CAPPED
 * (Spring AI's own log-prompt/log-completion handlers are uncapped, which is why they stay pinned
 * false and this is the one governed path). Matches the upstream OTel GenAI default and the
 * ProviderCallLogger rule.
 */
class ContentRedactionTest {

    static final String PROMPT_MARKER = "TOP-SECRET-PROMPT-CONTENT-a7x9";
    static final String COMPLETION_MARKER = "TOP-SECRET-ANSWER-CONTENT-k3m2";

    static String chatResponseJson() {
        return """
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"%s %s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}"""
                .formatted(COMPLETION_MARKER, "x".repeat(300));
    }

    abstract static class Base {
        @RegisterExtension
        static WireMockExtension openAiMock = WireMockExtension.newInstance()
                .options(wireMockConfig().dynamicPort()).build();

        @DynamicPropertySource
        static void props(DynamicPropertyRegistry registry) {
            registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
            registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
        }

        @LocalServerPort int port;
        @Autowired TestRestTemplate rest;

        ListAppender<ILoggingEvent> contentLog;

        @BeforeEach
        void reset() {
            OtelTestSpanConfig.reset();
            openAiMock.resetAll();
            openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                    .willReturn(okJson(chatResponseJson())));
            contentLog = new ListAppender<>();
            contentLog.start();
            ((Logger) LoggerFactory.getLogger("pointsman.content-capture")).addAppender(contentLog);
        }

        @AfterEach
        void detach() {
            ((Logger) LoggerFactory.getLogger("pointsman.content-capture")).detachAppender(contentLog);
        }

        void chat(String content) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>("""
                            {"model":"gpt-4o-mini","messages":[{"role":"user","content":"%s"}]}"""
                            .formatted(content), headers), String.class);
        }

        List<SpanData> awaitServerSpan() {
            return OtelTestSpanConfig.awaitSpan(
                    s -> s.getName().startsWith("http post /v1"), Duration.ofSeconds(5));
        }

        String allLoggedContent() {
            return contentLog.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .reduce("", (a, b) -> a + "\n" + b);
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @ActiveProfiles("test")
    @WithOtelTracing
    class DefaultOff extends Base {

        @Test
        void noPromptOrCompletionContentOnAnySignalByDefault() {
            chat(PROMPT_MARKER);
            List<SpanData> spans = awaitServerSpan();

            // Not on any span attribute of any span in the trace…
            for (SpanData span : spans) {
                span.getAttributes().forEach((key, value) -> assertThat(String.valueOf(value))
                        .as("span %s attribute %s must not carry content", span.getName(), key.getKey())
                        .doesNotContain(PROMPT_MARKER)
                        .doesNotContain(COMPLETION_MARKER));
            }
            // …and not in the content-capture log either (the handler bean does not exist).
            assertThat(allLoggedContent())
                    .doesNotContain(PROMPT_MARKER)
                    .doesNotContain(COMPLETION_MARKER);
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @ActiveProfiles("test")
    @WithOtelTracing
    @TestPropertySource(properties = {
            "pointsman.observability.otel.capture-content=true",
            "pointsman.observability.otel.capture-content-max-bytes=64"
    })
    class CaptureOn extends Base {

        @Test
        void contentIsLoggedTraceCorrelatedAndByteCapped() {
            chat(PROMPT_MARKER + " " + "y".repeat(300));   // prompt well past the 64-byte cap
            List<SpanData> spans = awaitServerSpan();
            String traceId = spans.stream().filter(s -> s.getName().startsWith("http post /v1"))
                    .findFirst().orElseThrow().getTraceId();

            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertThat(allLoggedContent()).contains(PROMPT_MARKER));

            String logged = allLoggedContent();
            // Trace-correlated: the log line carries the request's traceId.
            assertThat(logged).contains("[trace=" + traceId + "]");
            // Byte-capped, visibly: the cap marker is present and the oversized tail is NOT.
            assertThat(logged).contains("[capped at 64 bytes");
            assertThat(logged).doesNotContain("y".repeat(200));
            assertThat(logged).contains(COMPLETION_MARKER.substring(0, 10));   // completion captured too

            // Spans stay content-free even with capture ON — content goes to logs (Spring AI 1.1's
            // model: their conventions put no content on span attributes, and we add none).
            for (SpanData span : spans) {
                span.getAttributes().forEach((key, value) -> assertThat(String.valueOf(value))
                        .doesNotContain(PROMPT_MARKER));
            }
        }
    }
}
