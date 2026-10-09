package dev.pointsman.gateway.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.GatewayExceptionHandler;
import dev.pointsman.gateway.exception.BadGatewayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Invariant 5 on the ERROR path: a provider's error body is never logged. A body can echo the
 * caller's prompt or the operator's credential, and the live probe of 9 October 2026 found one
 * logged verbatim four times (Spring AI's retry listener, the ladder's attempt and exhaustion
 * warnings, and a rendered exception cause).
 *
 * <p>Every test drives the REAL gateway (WireMock as the upstream for every code-backed provider),
 * captures EVERY logger at DEBUG for the whole interval, and renders each event the way an
 * appender would - message plus the full throwable, every cause and every suppressed exception.
 * The canaries sit at the very START and the very END of the body, so neither truncation nor an
 * abbreviation can pass. The operational metadata the owner kept (upstream status, closed
 * category, provider, attempt number) must still be there: silence is not the fix.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ProviderErrorBodyLogRedactionTest {

    @RegisterExtension
    static WireMockExtension upstream = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", upstream::baseUrl);
        registry.add("spring.ai.anthropic.base-url", upstream::baseUrl);
        registry.add("spring.ai.ollama.base-url", upstream::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired GatewayExceptionHandler handler;
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired dev.pointsman.gateway.routing.CooldownCache cooldownCache;

    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
    private final Map<String, Level> savedLevels = new java.util.HashMap<>();
    private PatternLayout layout;
    private String head;
    private String tail;

    @BeforeEach
    void captureEverything() {
        head = "CANARY-HEAD-" + UUID.randomUUID();
        tail = "CANARY-TAIL-" + UUID.randomUUID();
        upstream.resetAll();
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern("%-5level [%thread] %logger %mdc - %msg%n%ex{full}");
        layout.start();
        captured.start();
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(captured);
        // DEBUG everywhere that touches a provider error: changing a level is not redaction, so
        // the quietest line must be clean too. Every OTHER logger is captured at its configured
        // level (the root's); Spring web's own DEBUG logs whole response bodies - completions
        // included - and is a content-logging level by design, not a provider-error path.
        for (String name : List.of("dev.pointsman", "org.springframework.ai",
                "org.springframework.retry", "io.github.resilience4j", "reactor")) {
            Logger l = context.getLogger(name);
            savedLevels.put(name, l.getLevel());
            l.setLevel(Level.DEBUG);
        }
    }

    @AfterEach
    void detach() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(captured);
        savedLevels.forEach((name, level) -> context.getLogger(name).setLevel(level));
        captured.stop();
    }

    // ── (a) sync, plain-text body, 5xx retried by Spring AI's listener and the ladder ──────────

    @Test
    void aSyncFiveHundredNeverLogsItsBodyButKeepsStatusCategoryProviderAndAttempt() {
        everyUpstreamAnswers(aResponse().withStatus(500).withBody(plainBody()));

        chat(false);

        String logs = settledLogs("[ladder-exhausted]");
        assertNoCanary(logs);
        assertThat(logs).contains("[ladder] attempt 1").contains("upstream_error")
                .contains("openai").contains("500");
        assertThat(logs).as("Spring AI's retry signal survives, sanitized").contains("Retry error. Retry count:");
    }

    // ── (a') sync, JSON body (the shape the strategies parse) ──────────────────────────────────

    @Test
    void aJsonErrorBodyIsNotLoggedEitherAtAnyLevel() {
        everyUpstreamAnswers(aResponse().withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"" + head + " upstream exploded " + tail
                        + "\",\"type\":\"server_error\"}}"));

        chat(false);

        String logs = settledLogs("[ladder-exhausted]");
        assertNoCanary(logs);
        assertThat(logs).contains("[ladder] attempt 1").contains("500");
    }

    // ── (b) streaming ──────────────────────────────────────────────────────────────────────────

    @Test
    void aStreamingFailureNeverLogsTheBody() {
        everyUpstreamAnswers(aResponse().withStatus(500).withBody(plainBody()));

        chat(true);

        String logs = settledLogs("[ladder-exhausted]");
        assertNoCanary(logs);
        assertThat(logs).contains("[ladder/stream] attempt 1").contains("openai").contains("500");
    }

    // ── (c) transient 503 retried, then ladder exhaustion; plus the operator-action lines ───────

    @Test
    void aRetriedTransientErrorThatExhaustsTheLadderNeverLogsTheBody() {
        everyUpstreamAnswers(aResponse().withStatus(503).withBody(plainBody()));

        chat(false);

        String logs = settledLogs("[ladder-exhausted]");
        assertNoCanary(logs);
        assertThat(logs).contains("[ladder-exhausted]").contains("ProviderUnavailableException")
                .contains("503");
    }

    @Test
    void theUpstreamAuthAndBillingOperatorLinesKeepTheirStatusButNotTheBody() {
        everyUpstreamAnswers(aResponse().withStatus(401).withBody(plainBody()));
        chat(false);
        String auth = settledLogs("[ladder-exhausted]");
        assertNoCanary(auth);
        assertThat(auth).contains("OPERATOR ACTION").contains("401");

        captured.list.clear();
        everyUpstreamAnswers(aResponse().withStatus(402).withBody("insufficient balance " + plainBody()));
        chat(false);
        String billing = settledLogs("[ladder-exhausted]");
        assertNoCanary(billing);
        assertThat(billing).contains("OPERATOR ACTION").contains("402");
    }

    @Test
    void aNonRetryableFourHundredNeverLogsTheBody() {
        everyUpstreamAnswers(aResponse().withStatus(400).withBody(plainBody()));

        chat(false);

        String logs = settledLogs("Non-retryable provider error");
        assertNoCanary(logs);
        assertThat(logs).contains("InvalidRequestException").contains("400");
    }

    // ── (d) a nested cause chain reaching the generic handler ──────────────────────────────────

    @Test
    void aNestedCauseChainIsSummarizedWithoutAnyMessageInTheChain() {
        IOException root = new IOException(head + " socket said " + tail);
        TransientAiException ai = new TransientAiException("HTTP 500 - " + head + " body " + tail, root);
        BadGatewayException mapped = new BadGatewayException("openai", "gpt-4o-mini", ai);
        RuntimeException wrapper = new RuntimeException("wrapped: " + mapped.getMessage(), mapped);
        wrapper.addSuppressed(new IllegalStateException(tail));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        handler.handleGeneric(wrapper, request);

        String logs = render();
        assertNoCanary(logs);
        assertThat(logs).contains("Unexpected gateway exception")
                .contains("BadGatewayException").contains("TransientAiException").contains("500");
    }

    @Test
    void aGatewayInternalExceptionStillLogsItsStackTrace() {
        IllegalStateException internal = new IllegalStateException("internal invariant broke");
        handler.handleGeneric(internal, new MockHttpServletRequest("POST", "/v1/chat/completions"));

        assertThat(render()).contains("internal invariant broke")
                .contains("at dev.pointsman.gateway.security.ProviderErrorBodyLogRedactionTest");
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private String plainBody() {
        return head + " upstream exploded; the user wrote: 'my secret prompt' key=sk-live-abc " + tail;
    }

    /** Fresh routing state each time, so every case really reaches every provider. */
    private void everyUpstreamAnswers(ResponseDefinitionBuilder response) {
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        upstream.resetAll();
        upstream.stubFor(post(anyUrl()).willReturn(response));
    }

    private void chat(boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"gpt-4o-mini","stream":%s,"messages":[{"role":"user","content":"hello"}]}"""
                        .formatted(stream), headers), String.class);
    }

    /** Waits for the terminal line, then a short settle so late async lines are inside the interval too. */
    private String settledLogs(String terminalMarker) {
        await().atMost(Duration.ofSeconds(20)).until(() -> render().contains(terminalMarker));
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return render();
    }

    private String render() {
        List<ILoggingEvent> events;
        synchronized (captured) {
            events = new ArrayList<>(captured.list);
        }
        StringBuilder all = new StringBuilder();
        for (ILoggingEvent e : events) {
            all.append(layout.doLayout(e));
        }
        return all.toString();
    }

    private void assertNoCanary(String logs) {
        assertThat(logs).as("events were captured").isNotBlank();
        assertThat(logs).as("the START of a provider error body reached a log").doesNotContain(head);
        assertThat(logs).as("the END of a provider error body reached a log").doesNotContain(tail);
    }
}
