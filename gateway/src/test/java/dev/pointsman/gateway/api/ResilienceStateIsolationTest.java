package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import dev.pointsman.gateway.routing.CooldownCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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

import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>M-RESILIENCE-STATE-ISOLATED</b> — the pin for the estate-parity flake found during P6b review.
 *
 * <p><b>The defect.</b> Circuit breakers and the cooldown cache are SHARED SINGLETON state inside a
 * test class's Spring context. A test that deliberately makes providers fail leaves that state dirty:
 * an opened breaker survives for {@code wait-duration-in-open-state} (10s), so a LATER method in the
 * same class can exhaust the fallback ladder and get {@code all_allowed_models_unavailable} instead of
 * the response its own stub set up. Whether that happened depended on how fast the methods ran, which
 * is why {@code StreamingErrorEventTest} passed twice and failed once across three estate runs.
 *
 * <p><b>Why this pin is shaped like this.</b> The original failure was a RACE — reproducing it by
 * waiting for luck is not a gate. So this pin makes the leak DETERMINISTIC: {@link #tripTheBreakerOpen()}
 * drives enough failures to push a breaker past its threshold and asserts it is actually OPEN, then
 * {@link #theNextTestSeesCleanState()} asserts a perfectly-stubbed request still succeeds. That second
 * assertion holds ONLY because {@code @BeforeEach} resets the shared state; delete the reset and it
 * fails — which is the reproduction, on demand, every run.
 *
 * <p>Method order is fixed ({@link MethodOrderer.OrderAnnotation}) because the property under test is
 * inherently ordered: "state left by an earlier test must not reach a later one."
 *
 * <p><b>Scope — this pins a real invariant, and is NOT the fix for KI-1.</b> The full-estate flake in
 * {@code StreamingErrorEventTest} is not breaker-caused: registries are per-class (proven by identity
 * experiment) so nothing leaks in, and that class is green standalone so nothing leaks within. What
 * this pin guards is genuine and independently reproducible — remove the reset and the leak appears as
 * an HTTP 503 — it simply is not the cause of KI-1. See {@code docs/known-issues.md} → KI-1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ResilienceStateIsolationTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void providerBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;

    @Autowired TestRestTemplate restTemplate;
    @Autowired CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    /** THE FIX UNDER TEST. Removing this body is the mutation that turns the pin RED. */
    @BeforeEach
    void resetSharedResilienceState() {
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        cooldownCache.clearAll();
    }

    @Test
    @Order(1)
    @DisplayName("a test that deliberately fails every provider leaves at least one breaker OPEN")
    void tripTheBreakerOpen() {
        // Every rung fails: all three providers point at this mock, which 500s.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"upstream is down\"}}")));

        // Past minimum-number-of-calls (5) at a 100% failure rate → the breaker must open.
        for (int i = 0; i < 8; i++) {
            chat("a request whose every candidate fails");
        }

        boolean anyOpen = circuitBreakers.getAllCircuitBreakers().stream()
                .anyMatch(cb -> cb.getState() == CircuitBreaker.State.OPEN
                        || cb.getState() == CircuitBreaker.State.FORCED_OPEN);
        assertThat(anyOpen)
                .as("the failure-inducing test must genuinely dirty the shared breaker state — "
                        + "otherwise the next assertion proves nothing")
                .isTrue();
    }

    @Test
    @Order(2)
    @DisplayName("M-RESILIENCE-STATE-ISOLATED: the NEXT test sees clean state and its own stub wins")
    void theNextTestSeesCleanState() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c1","object":"chat.completion","created":1,"model":"gpt-4o-mini",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},
                         "finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));

        ResponseEntity<String> res = chat("a request that should simply succeed");

        assertThat(res.getStatusCode().value())
                .as("a breaker opened by the PREVIOUS test must not reach this one — "
                        + "503 here means the shared resilience state leaked across tests")
                .isEqualTo(200);
        assertThat(res.getBody()).doesNotContain("all_allowed_models_unavailable");
        assertThat(res.getBody()).contains("ok");
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of(
                "model", "gpt-4o-mini",
                "messages", java.util.List.of(Map.of("role", "user", "content", content)));
        return restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
