package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.ratelimit.LedgerBudgetOracle;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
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
import java.time.Instant;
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
 * The end-to-end budget proofs, over the real stack (Redis counter + async ledger writer + oracle):
 * <ul>
 *   <li><b>Deny at cap (402)</b> — the per-attempt budget reserve (S4) denies the request that would
 *       exceed the cap with a <b>402 budget_exhausted</b> (the honest money stop, not a 429 admit
 *       dimension), and the fail-closed ledger oracle, summing the exact {@code usage_events} rows the
 *       writer created, makes the same over/under calls.</li>
 *   <li><b>One budget counter per scope</b> — spend on model A and model B lands on the SAME counter, so
 *       the cap is cumulative across models/request-types (not multiplied by them), and the counter's
 *       verdicts agree with the ledger oracle's on the same spend history.</li>
 *   <li><b>Per-model pricing</b> — a model with {@link dev.pointsman.gateway.tenancy.PricingProperties} rates
 *       bills input/output at those rates; the ledger row carries the per-model cost, not the flat
 *       {@code price-per-1k-tokens} fallback.</li>
 * </ul>
 *
 * <p>Models are given explicit test rates below (which also puts them in the {@code ModelCatalog}, so the
 * resolver passes them through EXACTLY — a fuzzy rewrite to a differently-priced catalog model would
 * silently change every cost in these tests): {@code gpt-e2e-a}/{@code gpt-e2e-b} at $1/1k in+out → a
 * 100-token (40 prompt / 60 completion) response costs $0.10; {@code gpt-4o} keeps its shipped
 * application.yml rates (0.0025 / 0.01 per 1k → the same response costs $0.0007).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
@dev.pointsman.gateway.observability.WithOtelTracing   // O-1 (G-B): the 402's budget events, asserted on the real money path
class BudgetEndToEndTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final UUID DENY_KEY = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID CROSS_MODEL_KEY = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID PRICED_KEY = UUID.fromString("55555555-5555-5555-5555-555555555555");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // flat fallback: $1 / 1k
        // Test models at $1/1k input AND output → every 100-token stub response bills exactly $0.10.
        registry.add("pointsman.pricing.models.gpt-e2e-a.input-per-1k", () -> "1.0");
        registry.add("pointsman.pricing.models.gpt-e2e-a.output-per-1k", () -> "1.0");
        registry.add("pointsman.pricing.models.gpt-e2e-b.input-per-1k", () -> "1.0");
        registry.add("pointsman.pricing.models.gpt-e2e-b.output-per-1k", () -> "1.0");
        // Keyless traffic (require-virtual-key=false, the test profile default) runs as the shared
        // anonymous identity with the default-key limits — capped like any key, on the "key=anon" counter.
        registry.add("pointsman.auth.default-key.budget-usd", () -> "0.25");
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

    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;

    /** SEEDED SINCE THE COLUMNS RETIRED: a cost RULE speaks for each mocked key - root-scoped,
     *  credential-pinned, calendar-day window (the measured equivalent of the old tumbling day)
     *  - so these 402 pins assert the real (and only) enforcement mechanism. */
    private void seedBudgetRule(java.util.UUID keyId, String budgetUsd) {
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", keyId),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                java.util.Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, keyId.toString()),
                java.util.List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal(budgetUsd),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
    }

    @Test
    void budgetDeniesOverCapViaRedisCounterAndTheLedgerOracleSumsTheWriterRows() throws Exception {
        // A key with ONLY a $0.25 budget (rpm/tpm/concurrency unlimited → those dimensions pass trivially).
        IdentityBundle bundle = keyBudget(DENY_KEY, "0.25");
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        seedBudgetRule(DENY_KEY, "0.25");
        stubModel("gpt-e2e-a");
        dev.pointsman.gateway.observability.OtelTestSpanConfig.reset();   // scope the event capture to THIS flow

        // Each request bills $0.10. With a $0.25 cap: two admit, the third would exceed → 402 budget.
        assertThat(chat("gpt-e2e-a", "req-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat("gpt-e2e-a", "req-2", 50).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat("gpt-e2e-a", "req-3", 50);
        // S4: budget exhaustion is a 402 from the per-attempt reserve (the money stop), not a 429 admit
        // dimension — the reserve of req-3 against the reconciled $0.20 counter exceeds the $0.25 cap.
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(third.getBody()).contains("budget_exhausted");
        // REQ-S4-07 (B-7): the 402 body carries the cheapest eligible price + the remaining balance.
        assertThat(third.getBody()).contains("cheapest_price").contains("remaining_balance");

        // O-1 (G-B): the money story is in the trace — the served requests carry budget.reserved and
        // budget.reconciled events on their attempt spans; the 402 carries budget.exhausted.
        java.util.List<String> allEvents = dev.pointsman.gateway.observability.OtelTestSpanConfig
                .finishedSpans().stream()
                .flatMap(s -> s.getEvents().stream())
                .map(io.opentelemetry.sdk.trace.data.EventData::getName)
                .toList();
        assertThat(allEvents)
                .as("a normal serve reserves and reconciles; the 402 emits budget.exhausted")
                .contains("budget.reserved", "budget.reconciled", "budget.exhausted");

        // The async writer recorded the two admitted requests' spend to the ledger ($0.10 each).
        awaitApiKeySpend(DENY_KEY, new BigDecimal("0.20"));

        // The fail-closed ledger oracle, summing THOSE rows, makes the correct over/under call.
        LedgerBudgetOracle oracle = new LedgerBudgetOracle(usageEvents, ruleRepo, java.time.Clock.systemUTC());
        assertThat(oracle.withinBudget(bundle, "gpt-e2e-a", new BigDecimal("0.10"))).isFalse();  // 0.20+0.10 > 0.25
        assertThat(oracle.withinBudget(bundle, "gpt-e2e-a", new BigDecimal("0.01"))).isTrue();   // 0.20+0.01 < 0.25
    }

    @Test
    void crossModelSpendDrawsDownOneBudgetCounterPerScope() throws Exception {
        // Same $0.25 cap; the spend is split across TWO models. If the budget counter fragmented per
        // (model, request-type), each fragment would sit at $0.10 and the third request would be admitted —
        // the cap silently multiplied by the number of models. One counter per scope denies it.
        IdentityBundle bundle = keyBudget(CROSS_MODEL_KEY, "0.25");
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        seedBudgetRule(CROSS_MODEL_KEY, "0.25");
        stubModel("gpt-e2e-a");

        assertThat(chat("gpt-e2e-a", "cm-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // model A: $0.10
        assertThat(chat("gpt-e2e-b", "cm-2", 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // model B: $0.10
        ResponseEntity<String> third = chat("gpt-e2e-b", "cm-3", 50);                         // model B again
        assertThat(third.getStatusCode()).as("cross-model spend shares one cap").isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(third.getBody()).contains("budget_exhausted");

        // Counter ↔ ledger agreement on the SAME spend history (their disagreement was the bug): the ledger
        // oracle also holds $0.20 TOTAL for the key — it denies the same next-$0.10 the counter just denied,
        // and admits a small spend the counter would also admit.
        awaitApiKeySpend(CROSS_MODEL_KEY, new BigDecimal("0.20"));
        LedgerBudgetOracle oracle = new LedgerBudgetOracle(usageEvents, ruleRepo, java.time.Clock.systemUTC());
        assertThat(oracle.withinBudget(bundle, "gpt-e2e-b", new BigDecimal("0.10"))).isFalse();
        assertThat(oracle.withinBudget(bundle, "gpt-e2e-b", new BigDecimal("0.01"))).isTrue();
        // …and the live counter agrees with that under-cap verdict: a small request still admits.
        assertThat(chat("gpt-e2e-a", "cm-4", 5).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void ledgerRowCarriesThePerModelCostNotTheFlatRate() throws Exception {
        // gpt-4o has shipped rates (input 0.0025/1k, output 0.01/1k) → 40 prompt + 60 completion tokens
        // bill (0.0025×40 + 0.01×60)/1000 = $0.0007 — not the flat fallback's $0.10 for the same tokens.
        IdentityBundle bundle = keyBudget(PRICED_KEY, "5.00");
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        seedBudgetRule(PRICED_KEY, "5.00");
        stubModel("gpt-4o");

        assertThat(chat("gpt-4o", "priced-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);

        awaitApiKeySpend(PRICED_KEY, new BigDecimal("0.0007"));
        BigDecimal spent = usageEvents.sumCostByApiKeyIdSince(PRICED_KEY, Instant.EPOCH);
        assertThat(spent).isEqualByComparingTo("0.0007");            // per-model input/output rates
        assertThat(spent).isNotEqualByComparingTo("0.10");           // NOT the flat $1/1k fallback
    }

    @Test
    void keylessTrafficIsCappedByTheDefaultKeyBudget() {
        // No Authorization header at all: the filter authenticates the request as the shared anonymous
        // identity (default-key budget $0.25) and budget enforces on the "key=anon" counter — the ported
        // legacy default-key-budget behavior — a 402 money stop, now from S4's per-attempt reserve.
        stubModel("gpt-e2e-a");

        assertThat(keylessChat("gpt-e2e-a", "anon-1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(keylessChat("gpt-e2e-a", "anon-2").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = keylessChat("gpt-e2e-a", "anon-3");
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(third.getBody()).contains("budget_exhausted");

        // Anonymous usage is still recorded — as rows with NULL scope ids (the anonymous identity has no
        // key/org), the post-cutover representation of the legacy "recorded under the default key".
        long deadline = System.currentTimeMillis() + 5_000;
        List<dev.pointsman.gateway.tenancy.UsageEvent> anonRows = List.of();
        while (System.currentTimeMillis() < deadline && anonRows.size() < 2) {
            anonRows = usageEvents.findAll().stream()
                    .filter(e -> e.getApiKeyId() == null && e.getOrgId() == null).toList();
            if (anonRows.size() < 2) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) { }
            }
        }
        assertThat(anonRows).as("keyless requests recorded with null scope ids").hasSizeGreaterThanOrEqualTo(2);
        // Phase A: the budget-DENIED third request also lands — as a 402 failure row billing 0.
        // The billed rows still carry exactly the reconciled 0.10 each.
        assertThat(anonRows.stream().filter(e -> e.getStatus() != null && e.getStatus() < 400))
                .allSatisfy(e -> assertThat(e.getCostUsd()).isEqualByComparingTo("0.10"));
        assertThat(anonRows.stream().filter(e -> e.getStatus() != null && e.getStatus() >= 400))
                .allSatisfy(e -> {
                    assertThat(e.getErrorType()).isEqualTo("budget_exhausted");
                    assertThat(e.getCostUsd()).isEqualByComparingTo("0");
                });
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    /** A standalone key (no org/app/user) whose only limit is a budget cap. */
    private static IdentityBundle keyBudget(UUID keyId, String budget) {
        return dev.pointsman.gateway.identity.TestBundles.bundle(keyId, true, null, null, null, IdentityBundle.Limits.NONE /* the budget lives as a seeded RULE now */, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
    }

    /** Stubs the provider to answer every call with a 100-token (40 prompt / 60 completion) response
     *  attributed to {@code model}. (The gateway's response model is the ROUTED model, so requests must
     *  use exact catalog names — see the class javadoc.) */
    private void stubModel(String model) {
        String body = """
                {"id":"c1","object":"chat.completion","created":1700000000,"model":"%s",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""".formatted(model);
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(body)));
    }

    private ResponseEntity<String> keylessChat(String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);   // no Authorization header
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content
                + "\"}],\"max_tokens\":50,\"stream\":false}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> chat(String model, String content, int maxTokens) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("budget-key"));
        // Unique content per request → a cache miss → the provider is actually called and spend recorded.
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content
                + "\"}],\"max_tokens\":" + maxTokens + ",\"stream\":false}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    /** Polls until the async writer has recorded the expected cumulative spend for the key (or times out). */
    private void awaitApiKeySpend(UUID keyId, BigDecimal expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        BigDecimal spent = BigDecimal.ZERO;
        while (System.currentTimeMillis() < deadline) {
            spent = usageEvents.sumCostByApiKeyIdSince(keyId, Instant.EPOCH);
            if (spent.compareTo(expected) == 0) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(spent).as("writer-recorded spend for the key").isEqualByComparingTo(expected);
    }
}
