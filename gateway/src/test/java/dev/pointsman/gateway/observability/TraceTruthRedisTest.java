package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import org.junit.jupiter.api.Tag;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * O-6 Q3 — the telemetry does not LIE about a dead Redis (test-only; Option-1 ruling). The gateway is
 * fail-open: with Redis down it keeps serving degraded, so we do NOT wire Redis into the readiness
 * traffic-gate (that would drain a degraded-but-working instance into a self-inflicted outage). Instead
 * we prove the two operator-visible truths already hold:
 *
 * <ol>
 *   <li>{@code /actuator/health} flips to 503 with a {@code redis} component reporting DOWN (Boot's
 *       auto-wired indicator over the two LettuceConnectionFactory beans);</li>
 *   <li>{@code pointsman_budget_failclosed_active} fires — budget enforcement dropped to estimate-only.</li>
 * </ol>
 *
 * <p>Before/after contrast (Redis UP → DOWN) proves /health tracks the REAL Redis state, not a constant.
 * Mutation: neuter the {@code pointsman_budget_failclosed_active} increment in {@code RequestBudgetGate} →
 * assertion (2) reddens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.endpoint.health.show-details=always",
})
@ActiveProfiles("test")
@Testcontainers
@Tag("hardening")   // real-Redis-under-load chaos (kill Redis, observe the health flip): the flip latency
                    // depends on Lettuce's command timeout + Docker responsiveness, unbounded under a
                    // saturated estate — so it lives in the -Phardening tier with the kill-9/soak/herd
                    // tests (cf. CooldownRedisDownHerdTest), NOT the fast inner loop. Run: -Phardening.
class TraceTruthRedisTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final UUID KEY = UUID.fromString("66666666-6666-6666-6666-666666666666");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.pricing.models.gpt-4o-mini.input-per-1k", () -> "1.0");
        registry.add("pointsman.pricing.models.gpt-4o-mini.output-per-1k", () -> "1.0");
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;

    @MockBean IdentityResolver identityResolver;

    @Test
    void healthAndTheFailClosedMetricTellTheTruthWhenRedisDies() {
        IdentityBundle bundle = TestBundles.bundle(KEY, true, null, null, null, IdentityBundle.Limits.NONE /* budgets live as rules; the fail-closed signal needs no cap */, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        stubModel("gpt-4o-mini");
        var credential = dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL;
        var scope = dev.pointsman.gateway.core.store.Derivation.rootScopeId();
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(UUID.randomUUID(), scope,
                        Map.of(credential, KEY.toString()), List.of(credential),
                        dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("100"),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MONTH,
                                new dev.pointsman.gateway.core.limit.CalendarAnchor(java.time.ZoneId.of("UTC"),
                                        java.time.LocalTime.MIDNIGHT, 1)),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK, credential, null)));
        ruleSnapshot.reload();

        // Redis UP — /health is UP and the redis component is UP.
        String up = health();
        assertThat(up).as("before: /health UP").contains("\"status\":\"UP\"").contains("\"redis\"");
        chat("first, redis up", 200);   // reserves via the Redis counter — the healthy path

        // Redis DIES.
        REDIS.stop();

        // A request now exercises Redis (budget reserve) → the connection breaks and the reserve fails
        // over to the ledger (fail-closed) → the metric fires; the gateway still SERVES (fail-open), it
        // does not drop the request. Driving it first also marks the Lettuce connection dead, so the
        // subsequent health PING fails FAST instead of blocking on the command timeout.
        chat("second, redis down", 503);

        // (1) /health reflects the dead Redis — 503 with redis DOWN (not a lie of UP). Poll generously:
        // the first PING after stop can block on Lettuce's command timeout (~60s worst case) before the
        // indicator reports DOWN, and under a loaded estate the broken-connection detection lags —
        // so the ceiling must clear the command timeout, not race it (the O-6 estate-flake fix).
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2))
                .until(() -> health().contains("\"redis\":{\"status\":\"DOWN\""));
        ResponseEntity<String> h = rest.getForEntity("http://localhost:" + port + "/actuator/health", String.class);
        assertThat(h.getStatusCode().value()).as("/health is not fully-healthy with Redis down").isEqualTo(503);
        assertThat(h.getBody()).contains("\"status\":\"DOWN\"")
                .contains("\"redis\":{\"status\":\"DOWN\"");

        // (2) the operator-visible degraded signal fired — budget is estimate-only.
        io.micrometer.core.instrument.Counter failClosed =
                meters.find("pointsman_budget_failclosed_active").counter();
        assertThat(failClosed).as("pointsman_budget_failclosed_active exists once budget fails closed").isNotNull();
        assertThat(failClosed.count())
                .as("the fail-closed signal fired — Redis counter gone, budget enforced on the ledger estimate")
                .isGreaterThan(0.0);
    }

    private String health() {
        return String.valueOf(rest.getForEntity(
                "http://localhost:" + port + "/actuator/health", String.class).getBody());
    }

    private void stubModel(String model) {
        String body = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"" + model + "\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":60,\"total_tokens\":100}}");
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(body)));
    }

    private void chat(String content, int expectedStatus) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("q3-key"));
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content
                + "\"}],\"max_tokens\":60,\"stream\":false}";
        ResponseEntity<String> response = rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).as("real chat request must reach the provider: %s", response.getBody())
                .isEqualTo(expectedStatus);
    }
}
