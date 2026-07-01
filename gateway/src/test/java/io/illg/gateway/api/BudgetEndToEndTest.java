package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityResolver;
import io.illg.gateway.ratelimit.LedgerBudgetOracle;
import io.illg.gateway.ratelimit.RateLimitProperties;
import io.illg.gateway.tenancy.UsageEventRepository;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The end-to-end proof that budget actually works — writable only now that the new-path usage <b>writer</b>
 * exists. A key with a ${@code 0.25} budget runs requests that record real spend; budget then denies once
 * cumulative spend crosses the cap <b>two ways</b>:
 * <ul>
 *   <li>the live <b>Redis counter</b> (normal path) denies the request that would exceed the cap;</li>
 *   <li>the fail-closed <b>ledger oracle</b>, summing the exact {@code usage_events} rows the writer just
 *       created, denies an over-cap check and admits an under-cap one — the loop the writer closes.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class BudgetEndToEndTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final UUID KEY_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    // Each provider response bills 100 tokens → $0.10 at $1.00 / 1k tokens.
    private static final String OPENAI_CHAT_RESPONSE = """
            {"id":"c1","object":"chat.completion","created":1700000000,"model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("illg.redis.enabled", () -> "true");
        registry.add("illg.redis.cache.host", REDIS::getHost);
        registry.add("illg.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.redis.counter.host", REDIS::getHost);
        registry.add("illg.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.auth.identity-resolver-enabled", () -> "true");
        registry.add("illg.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // $1 / 1k tokens
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    UsageEventRepository usageEvents;

    @MockBean
    IdentityResolver identityResolver;

    @Test
    void budgetDeniesOverCapViaRedisCounterAndTheLedgerOracleSumsTheWriterRows() throws Exception {
        // A key with ONLY a $0.25 budget (rpm/tpm/concurrency unlimited → those dimensions pass trivially).
        IdentityBundle bundle = new IdentityBundle(KEY_ID, true, null, null, null,
                new IdentityBundle.Limits(null, null, new BigDecimal("0.25"), null, null),
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                Map.of(), List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));

        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(OPENAI_CHAT_RESPONSE)));

        // Each request bills $0.10. With a $0.25 cap: the first two admit, the third would exceed → 429 budget.
        assertThat(chat("req-1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat("req-2").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat("req-3");
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("budget");

        // The async writer recorded the two admitted requests' spend to the ledger ($0.10 each).
        awaitApiKeySpend(new BigDecimal("0.20"));

        // The fail-closed ledger oracle, summing THOSE rows, makes the correct over/under call.
        LedgerBudgetOracle oracle = new LedgerBudgetOracle(usageEvents, new RateLimitProperties());
        assertThat(oracle.withinBudget(bundle, "gpt-4o-mini", new BigDecimal("0.10"))).isFalse();  // 0.20+0.10 > 0.25
        assertThat(oracle.withinBudget(bundle, "gpt-4o-mini", new BigDecimal("0.01"))).isTrue();   // 0.20+0.01 < 0.25
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth("budget-key");   // one key → one shared budget counter
        // Unique content per request → a cache miss → the provider is actually called and spend recorded.
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}],"
                + "\"max_tokens\":50,\"stream\":false}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    /** Polls until the async writer has recorded the expected cumulative spend for the key (or times out). */
    private void awaitApiKeySpend(BigDecimal expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        BigDecimal spent = BigDecimal.ZERO;
        while (System.currentTimeMillis() < deadline) {
            spent = usageEvents.sumCostByApiKeyIdSince(KEY_ID, java.time.Instant.EPOCH);
            if (spent.compareTo(expected) == 0) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(spent).as("writer-recorded spend for the key").isEqualByComparingTo(expected);
    }
}
