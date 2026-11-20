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
    static void props(DynamicPropertyRegistry registry) throws java.io.IOException {
        var journal = java.nio.file.Files.createTempDirectory("pointsman-budget-journal-");
        registry.add("pointsman.usage.journal-directory", journal::toString);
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
        // Review of e8a52182: a GROUP request, so the per-attempt model reservation exists (a named model
        // reserves its model rules at admission), and a short emitter timeout, whose onTimeout disposes the
        // subscription: the same CANCEL a client abort produces, reliably before a delayed first chunk.
        registry.add("pointsman.routing.groups.grp-e2e.strategy", () -> "priority");
        registry.add("pointsman.routing.groups.grp-e2e.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.grp-e2e.candidates[0].model", () -> "gpt-e2e-a");
        registry.add("pointsman.routing.groups.grp-e2e.candidates[0].weight", () -> "1");
        registry.add("pointsman.streaming.sse-timeout-ms", () -> "1500");
        // gb1 (12 Nov 2026): members priced ABOVE the flat fallback ($1/1k above), so a group's NAME price is below its
        // members' - the shape of the defect (a group reserved its name's price, not its members').
        registry.add("pointsman.pricing.models.gpt-e2e-dear.input-per-1k", () -> "100.0");
        registry.add("pointsman.pricing.models.gpt-e2e-dear.output-per-1k", () -> "100.0");
        registry.add("pointsman.pricing.models.gpt-e2e-mid.input-per-1k", () -> "3.0");
        registry.add("pointsman.pricing.models.gpt-e2e-mid.output-per-1k", () -> "3.0");
        String[][] gbGroups = {
                {"grp-gb-dear", "gpt-e2e-dear"},
                {"grp-gb-mixed", "gpt-e2e-dear", "gpt-e2e-a"},
                {"grp-gb-mid", "gpt-e2e-mid"},
                {"grp-gb-dearmid", "gpt-e2e-dear", "gpt-e2e-mid"}};   // gb2: no member fits a small remaining balance
        for (String[] g : gbGroups) {
            registry.add("pointsman.routing.groups." + g[0] + ".strategy", () -> "priority");
            for (int i = 1; i < g.length; i++) {
                String m = g[i];
                registry.add("pointsman.routing.groups." + g[0] + ".candidates[" + (i - 1) + "].provider", () -> "openai");
                registry.add("pointsman.routing.groups." + g[0] + ".candidates[" + (i - 1) + "].model", () -> m);
                registry.add("pointsman.routing.groups." + g[0] + ".candidates[" + (i - 1) + "].weight", () -> "1");
            }
        }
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

    @Autowired
    dev.pointsman.gateway.tenancy.ProviderDispatchRepository dispatchRows;

    /** A spy on the real code-backed provider, so a test can make one request's send throw a Java Error through the
     *  real HTTP path. Reset after each test; every other request reaches WireMock as before. */
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    dev.pointsman.gateway.proxy.OpenAiProvider openAiProviderSpy;

    /**
     * Review of c036097b: the router fix settles a sync send and releases its reservation when the provider throws an
     * Error, but that did not show the HTTP request's own ledger row is written. An Error escaping the controller is
     * wrapped by Spring in a ServletException, which the generic handler should record. If it did not, the row would
     * appear only at the next restart, as a 503 accounting_interrupted from boot recovery.
     */
    @Test
    void aJavaErrorFromTheProviderOnASyncRequestWritesItsRequestRowThroughTheRequestPath() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "10")));
        String marker = "sync-java-error-" + key;
        stubModel("gpt-e2e-a");
        org.mockito.Mockito.doThrow(new StackOverflowError("simulated provider-layer Error"))
                .when(openAiProviderSpy).complete(org.mockito.ArgumentMatchers.argThat(r -> r != null
                        && r.messages() != null
                        && r.messages().stream().anyMatch(m -> String.valueOf(m.content()).contains(marker))));

        ResponseEntity<String> response = chat("gpt-e2e-a", marker, 50);
        assertThat(response.getStatusCode().isError()).as("an Error is an error response, never a 200").isTrue();

        List<dev.pointsman.gateway.tenancy.UsageEvent> rows = List.of();
        long deadline = System.currentTimeMillis() + 8_000;
        while (rows.isEmpty() && System.currentTimeMillis() < deadline) {
            rows = usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
            if (rows.isEmpty()) Thread.sleep(100);
        }
        assertThat(rows).as("exactly one request row, written by the request path").hasSize(1);
        var row = rows.get(0);
        assertThat(row.getRequestId()).as("it carries the request's identity").isNotNull();
        assertThat(row.getErrorType()).as("not a boot-recovery row").isNotEqualTo("accounting_interrupted");
        assertThat(row.getStatus()).isGreaterThanOrEqualTo(500);
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");

        List<dev.pointsman.gateway.tenancy.ProviderDispatch> sends = List.of();
        deadline = System.currentTimeMillis() + 10_000;
        while (sends.isEmpty() && System.currentTimeMillis() < deadline) {
            sends = dispatchRows.findAll().stream().filter(d -> key.equals(d.getApiKeyId())).toList();
            if (sends.isEmpty()) Thread.sleep(200);
        }
        assertThat(sends).as("the send is published on the running gateway").hasSize(1);
        assertThat(sends.get(0).getOutcome()).isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
    }

    /**
     * Review of e8a52182 (P1): a stream cancelled after its send left and before its first chunk left the
     * model reservation neither reconciled nor released, and the dispatch as an intent until restart. The send
     * may have generated (D-A5: an UNKNOWN send keeps the prompt-estimate charge), so the model-keyed counter
     * must settle to exactly the prompt estimate the request row charges: not the full reservation (stranded),
     * not zero (released). And the dispatch must publish on the running gateway.
     */
    @Test
    void aGroupStreamCancelledBeforeItsFirstChunkReconcilesItsModelReservationToThePromptEstimate() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "10")));
        UUID ruleId = seedModelCostRule(key, "gpt-e2e-a");
        String marker = "cancel-before-first-chunk-" + key;
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withFixedDelay(5_000)   // far past the 1.5 s emitter timeout: no chunk ever arrives in time
                        .withBody("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                + "\"model\":\"gpt-e2e-a\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"late\"},"
                                + "\"finish_reason\":null}]}\n\ndata: [DONE]\n\n")));

        chat("grp-e2e", marker, 50, true);   // returns when the emitter times out and the stream is cancelled

        assertThat(openAiMock.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                        urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))))
                .as("the send left before the cancel").hasSize(1);

        dev.pointsman.gateway.tenancy.UsageEvent row = null;
        long deadline = System.currentTimeMillis() + 8_000;
        while (row == null && System.currentTimeMillis() < deadline) {
            row = usageEvents.findAll().stream()
                    .filter(e -> key.equals(e.getApiKeyId())
                            && dev.pointsman.gateway.tenancy.UsageRecorder.SETTLEMENT_UNAVAILABLE.equals(e.getErrorType()))
                    .findFirst().orElse(null);
            if (row == null) Thread.sleep(100);
        }
        assertThat(row).as("an uncertain send is charged its prompt estimate, and says why").isNotNull();
        long promptEstimateMicros = row.getCostUsd().movePointRight(6).longValue();
        assertThat(promptEstimateMicros).isPositive();

        long counterMicros = -1;
        deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            counterMicros = sumCostCounters(ruleId.toString());
            if (counterMicros == promptEstimateMicros) break;
            Thread.sleep(100);
        }
        assertThat(counterMicros)
                .as("the model reservation settles to the prompt estimate: not stranded at the full reservation, "
                        + "not released to zero")
                .isEqualTo(promptEstimateMicros);

        List<dev.pointsman.gateway.tenancy.ProviderDispatch> sends = List.of();
        deadline = System.currentTimeMillis() + 10_000;
        while (sends.isEmpty() && System.currentTimeMillis() < deadline) {
            sends = dispatchRows.findAll().stream().filter(d -> key.equals(d.getApiKeyId())).toList();
            if (sends.isEmpty()) Thread.sleep(200);
        }
        assertThat(sends).as("the cancelled send is published by the running gateway, no restart").hasSize(1);
        assertThat(sends.get(0).getOutcome()).isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
        assertThat(sends.get(0).isStreaming()).isTrue();
        assertThat(sends.get(0).getCostUsd()).as("unknown is not zero").isNull();
    }

    /**
     * D-A5 as revised: a group stream that completes cleanly with zero chunks keeps its prompt-estimate charge
     * on the model-keyed counter too. This pins an ORDERING: the controller's doFinally runs before the router's
     * on completion, so the router must hand its attempt over in doOnComplete. From doFinally the serving
     * reconcile would find nothing, and the reservation would stay stranded at the full estimate.
     */
    @Test
    void aGroupStreamThatCompletesEmptyChargesItsModelReservationThePromptEstimate() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "10")));
        UUID ruleId = seedModelCostRule(key, "gpt-e2e-a");
        String marker = "empty-completion-" + key;
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("data: [DONE]\n\n")));

        chat("grp-e2e", marker, 50, true);

        dev.pointsman.gateway.tenancy.UsageEvent row = null;
        long deadline = System.currentTimeMillis() + 8_000;
        while (row == null && System.currentTimeMillis() < deadline) {
            row = usageEvents.findAll().stream()
                    .filter(e -> key.equals(e.getApiKeyId())
                            && dev.pointsman.gateway.tenancy.UsageRecorder.SETTLEMENT_UNAVAILABLE.equals(e.getErrorType()))
                    .findFirst().orElse(null);
            if (row == null) Thread.sleep(100);
        }
        assertThat(row).as("an empty completion is charged its prompt estimate, and says why").isNotNull();
        long promptEstimateMicros = row.getCostUsd().movePointRight(6).longValue();
        assertThat(promptEstimateMicros).isPositive();

        long counterMicros = -1;
        deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            counterMicros = sumCostCounters(ruleId.toString());
            if (counterMicros == promptEstimateMicros) break;
            Thread.sleep(100);
        }
        assertThat(counterMicros)
                .as("the model reservation settles to the prompt estimate: not stranded, not released")
                .isEqualTo(promptEstimateMicros);
    }

    /** A root-scoped, credential-pinned, model-keyed calendar-day COST rule: the kind of rule a GROUP request
     *  reserves per attempt (a named model's model rules reserve at admission instead). */
    private UUID seedModelCostRule(UUID keyId, String model) {
        UUID ruleId = UUID.nameUUIDFromBytes(("model-cost-" + keyId).getBytes());
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                ruleId, dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL, model,
                        dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, keyId.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("10"),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
        return ruleId;
    }

    @Autowired
    dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts;
    @Autowired
    org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    /**
     * THE RE-GRANT, CLOSED THROUGH THE REQUEST PATH (budget recovery design 4.1, phase 1). A tenant's Redis state is
     * lost after it spent; the next budgeted request used to be admitted against a counter that read as zero. It is
     * now refused 503 budget_recovering, the fence is visible to the operator, and attesting the balance reopens the
     * budget at the attested number, not at zero.
     */
    @Test
    void aLostTenantCounterRefusesUntilAttestedThenEnforcesTheAttestedBalance() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        String tag = dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId).toString();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles
                .bundle(keyId, true, orgId, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.randomUUID(), dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                java.util.Map.of(), java.util.List.of(),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("0.25"),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
        stubModel("gpt-e2e-a");
        if (adminAccounts.findAll().stream().noneMatch(a -> "fence-admin".equals(a.getUsername()))) {
            adminAccounts.save(new dev.pointsman.gateway.tenancy.AdminAccount("fence-admin",
                    passwordEncoder.encode("fence-pw"), dev.pointsman.gateway.tenancy.Role.ADMIN));
        }
        TestRestTemplate admin = rest.withBasicAuth("fence-admin", "fence-pw");

        assertThat(chat("gpt-e2e-a", "fence-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // $0.10 spent

        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        org.springframework.data.redis.core.StringRedisTemplate redis =
                new org.springframework.data.redis.core.StringRedisTemplate(f);
        redis.afterPropertiesSet();
        try {
            java.util.Set<String> counters = redis.keys("{" + tag + "}:limitrule:*");
            assertThat(counters).as("one cost counter on the tenant's tag").hasSize(1);
            String counterKey = counters.iterator().next();
            assertThat(redis.opsForValue().get(counterKey)).isEqualTo("100000");

            // Redis loses the tenant's budget state: its counter, its epoch and its counter set.
            redis.delete(java.util.List.of(counterKey, "{" + tag + "}:budget:epoch", "{" + tag + "}:budget:counters"));

            ResponseEntity<String> refused = chat("gpt-e2e-a", "fence-2", 50);
            assertThat(refused.getStatusCode()).as("never admitted against a counter that reads as zero")
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(refused.getBody()).contains("budget_recovering");
            assertThat(redis.hasKey(counterKey)).as("the refusal re-created nothing").isFalse();

            ResponseEntity<String> listed = admin.getForEntity("http://localhost:" + port + "/admin/budget/trust",
                    String.class);
            assertThat(listed.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(listed.getBody()).contains(tag).contains("FENCED");

            String attestUrl = "http://localhost:" + port + "/admin/budget/trust/" + tag + "/attest";
            ResponseEntity<String> missingGeneration = admin.postForEntity(attestUrl,
                    java.util.Map.of("evidence_ref", "reviewed current evidence",
                            "balances", java.util.Map.of(counterKey, 100_000L)), String.class);
            assertThat(missingGeneration.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(redis.hasKey(counterKey)).as("an invalid recovery cannot recreate a counter").isFalse();
            for (long invalidGeneration : new long[] {0, -1}) {
                var invalid = admin.postForEntity(attestUrl,
                        java.util.Map.of("expected_generation", invalidGeneration, "evidence_ref", "invalid generation",
                                "balances", java.util.Map.of(counterKey, 100_000L)), String.class);
                assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            }

            ResponseEntity<String> attested = admin.postForEntity(
                    "http://localhost:" + port + "/admin/budget/trust/" + tag + "/attest",
                    java.util.Map.of("expected_generation", 1, "evidence_ref", "reviewed spend and reservations for org " + orgId,
                            "balances", java.util.Map.of(counterKey, 100_000L)), String.class);
            assertThat(attested.getStatusCode()).as(attested.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(attested.getBody()).contains("\"generation\":2");

            assertThat(chat("gpt-e2e-a", "fence-3", 50).getStatusCode())
                    .as("0.10 attested + 0.10 <= 0.25").isEqualTo(HttpStatus.OK);
            ResponseEntity<String> overCap = chat("gpt-e2e-a", "fence-4", 50);
            assertThat(overCap.getStatusCode())
                    .as("0.20 + 0.10 > 0.25: the attested spend counts, the budget did not restart at zero")
                    .isEqualTo(HttpStatus.PAYMENT_REQUIRED);

            // A second incident occurs AFTER the first attestation and another successful request.
            // Reusing generation 1's payload (or two competing operators' copies) must not reopen
            // generation 2 with stale spend, even though its state is once again FENCED.
            redis.delete(java.util.List.of(counterKey, "{" + tag + "}:budget:epoch", "{" + tag + "}:budget:counters"));
            assertThat(chat("gpt-e2e-a", "fence-second-loss", 50).getStatusCode())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            ResponseEntity<String> stale = admin.postForEntity(attestUrl,
                    java.util.Map.of("expected_generation", 1, "evidence_ref", "first incident",
                            "balances", java.util.Map.of(counterKey, 100_000L)), String.class);
            assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(redis.hasKey(counterKey)).as("stale evidence cannot regrant spent budget").isFalse();
            var stillFenced = admin.getForEntity("http://localhost:" + port + "/admin/budget/trust", String.class);
            var slot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(stillFenced.getBody());
            var current = java.util.stream.StreamSupport.stream(slot.spliterator(), false)
                    .filter(row -> tag.equals(row.path("tag").asText())).findFirst().orElseThrow();
            assertThat(current.path("generation").asLong()).isEqualTo(2);
            assertThat(current.path("state").asText()).isEqualTo("FENCED");
            ResponseEntity<String> reviewed = admin.postForEntity(attestUrl,
                    java.util.Map.of("expected_generation", 2, "evidence_ref", "second incident reviewed",
                            "balances", java.util.Map.of(counterKey, 200_000L)), String.class);
            assertThat(reviewed.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(reviewed.getBody()).contains("\"generation\":3");
            assertThat(chat("gpt-e2e-a", "fence-after-second-attestation", 50).getStatusCode())
                    .as("the second attestation includes both successful requests")
                    .isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        } finally {
            f.destroy();
        }
    }

    @Autowired
    dev.pointsman.gateway.ratelimit.BudgetRecoveryBoundary recoveryBoundary;
    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    /**
     * P1 (batch 45), through the real request path: after a DECLARED restore, a tenant first seen without a trust row
     * and with no establishable creation after the boundary is refused 503 budget_recovering before any provider call,
     * is listed for the operator as RECOVERING, and the boundary is visible through the admin API. A DECLARED_RESTORE
     * boundary cannot be closed (409, review 46 R46-2); a COUNTER_STORE_LOSS boundary can, and closing reopens nothing.
     * The real-PostgreSQL/Redis cases are in BudgetRestoreRecoveryTest.
     */
    @Test
    void aTenantFirstSeenAfterADeclaredRestoreIsRefusedBeforeAnyProviderCall() {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        String tag = dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId).toString();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles
                .bundle(keyId, true, orgId, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.randomUUID(), dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                java.util.Map.of(), java.util.List.of(),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("0.25"),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
        stubModel("gpt-e2e-a");
        if (adminAccounts.findAll().stream().noneMatch(a -> "fence-admin".equals(a.getUsername()))) {
            adminAccounts.save(new dev.pointsman.gateway.tenancy.AdminAccount("fence-admin",
                    passwordEncoder.encode("fence-pw"), dev.pointsman.gateway.tenancy.Role.ADMIN));
        }
        TestRestTemplate admin = rest.withBasicAuth("fence-admin", "fence-pw");
        // A declared-restore boundary row inserted directly (membership not recorded: it holds every first-sight tag).
        // record(DECLARED_RESTORE) would also fence every TRUSTED tag of this SHARED context (Step 3 B2) and break the
        // tests that follow; that path is pinned on real stores by BudgetRestoreRecoveryTest.
        UUID boundary = UUID.randomUUID();
        jdbcTemplate.update("insert into budget_recovery_boundary (id, source, source_ref, boundary_at, recorded_at, "
                + "membership_recorded) values (?, 'DECLARED_RESTORE', ?, current_timestamp, current_timestamp, false)",
                boundary, "e2e-restore-" + orgId);
        String closeUrl = "http://localhost:" + port + "/admin/budget/recovery/" + boundary + "/close";
        UUID loss = null;
        try {
            var sends = com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/v1/chat/completions"));
            int providerCallsBefore = openAiMock.findAll(sends).size();

            ResponseEntity<String> held = chat("gpt-e2e-a", "restore-held-" + orgId, 50);

            assertThat(held.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(held.getBody()).contains("budget_recovering");
            assertThat(openAiMock.findAll(sends)).as("refused before any provider dispatch").hasSize(providerCallsBefore);
            assertThat(admin.getForEntity("http://localhost:" + port + "/admin/budget/trust", String.class).getBody())
                    .contains(tag).contains("RECOVERING");
            ResponseEntity<String> listed = admin.getForEntity("http://localhost:" + port + "/admin/budget/recovery",
                    String.class);
            assertThat(listed.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(listed.getBody()).contains(boundary.toString()).contains("\"source_ref\"")
                    .contains("DECLARED_RESTORE");
            assertThat(rest.getForEntity("http://localhost:" + port + "/admin/budget/recovery", String.class)
                    .getStatusCode()).as("operator-only").isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);

            assertThat(admin.postForEntity(closeUrl, java.util.Map.of("reason", " "), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            ResponseEntity<String> declaredClose = admin.postForEntity(closeUrl,
                    java.util.Map.of("reason", "test: the database was not restored"), String.class);
            assertThat(declaredClose.getStatusCode()).as("a declared restore boundary is never closed")
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(declaredClose.getBody()).contains("DECLARED_RESTORE boundary cannot be closed");

            loss = recoveryBoundary.record(dev.pointsman.gateway.ratelimit.BudgetRecoveryBoundary.Source.COUNTER_STORE_LOSS,
                    "e2e-loss-" + orgId);
            String lossClose = "http://localhost:" + port + "/admin/budget/recovery/" + loss + "/close";
            assertThat(admin.postForEntity(lossClose, java.util.Map.of("reason", "test: counter loss only, database intact"),
                    String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(admin.postForEntity(lossClose, java.util.Map.of("reason", "again"), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
            assertThat(chat("gpt-e2e-a", "restore-still-held-" + orgId, 50).getStatusCode())
                    .as("closing a boundary reopens nothing already held").isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            // TEST CLEANUP ONLY (shared context): a declared boundary cannot be closed through the product, so the rows
            // this test recorded are removed directly, so that later tests' first-sight tags are not held by them.
            for (UUID id : java.util.Arrays.asList(boundary, loss)) {
                if (id != null) {
                    jdbcTemplate.update("delete from budget_recovery_scope where boundary_id = ?", id);
                    jdbcTemplate.update("delete from budget_recovery_boundary where id = ?", id);
                }
            }
        }
    }

    /**
     * Step 3, B2, through the admin API: a TRUSTED tag is fenced (audited, the reviewed generation required), its next
     * budgeted request refuses 503 budget_recovering before any provider call, the inventory shows why, and an
     * attestation reopens it. Bad input is 400, a stale generation 409, an unknown tag 404, a repeat 200 unchanged.
     */
    @Test
    void anOperatorFencesATrustedTagThroughTheApiAndReopensItByAttestation() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        String tag = dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId).toString();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles
                .bundle(keyId, true, orgId, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.randomUUID(), dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                java.util.Map.of(), java.util.List.of(),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("0.25"),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
        stubModel("gpt-e2e-a");
        if (adminAccounts.findAll().stream().noneMatch(a -> "fence-admin".equals(a.getUsername()))) {
            adminAccounts.save(new dev.pointsman.gateway.tenancy.AdminAccount("fence-admin",
                    passwordEncoder.encode("fence-pw"), dev.pointsman.gateway.tenancy.Role.ADMIN));
        }
        TestRestTemplate admin = rest.withBasicAuth("fence-admin", "fence-pw");
        assertThat(chat("gpt-e2e-a", "op-fence-1-" + orgId, 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // $0.10
        String base = "http://localhost:" + port + "/admin/budget/trust/" + tag;

        assertThat(admin.postForEntity(base + "/fence", java.util.Map.of("expected_generation", 1, "evidence_ref", " "),
                String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(admin.postForEntity(base + "/fence", java.util.Map.of("expected_generation", 7, "evidence_ref", "x"),
                String.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(admin.postForEntity("http://localhost:" + port + "/admin/budget/trust/no-such-tag/fence",
                java.util.Map.of("expected_generation", 1, "evidence_ref", "x"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.postForEntity(base + "/fence", java.util.Map.of("expected_generation", 1, "evidence_ref", "x"),
                String.class).getStatusCode()).as("operator-only").isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);

        ResponseEntity<String> fenced = admin.postForEntity(base + "/fence",
                java.util.Map.of("expected_generation", 1, "evidence_ref", "ticket 7: a lost correction", "reason", "test"),
                String.class);
        assertThat(fenced.getStatusCode()).as(fenced.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(fenced.getBody()).contains("\"changed\":true");
        ResponseEntity<String> repeat = admin.postForEntity(base + "/fence",
                java.util.Map.of("expected_generation", 1, "evidence_ref", "ticket 7"), String.class);
        assertThat(repeat.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(repeat.getBody()).contains("\"changed\":false");

        var sends = com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/v1/chat/completions"));
        int before = openAiMock.findAll(sends).size();
        ResponseEntity<String> refused = chat("gpt-e2e-a", "op-fence-2-" + orgId, 50);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(refused.getBody()).contains("budget_recovering");
        assertThat(openAiMock.findAll(sends)).as("refused before any provider call").hasSize(before);
        assertThat(admin.getForEntity("http://localhost:" + port + "/admin/budget/trust", String.class).getBody())
                .contains(tag).contains("\"fenceReason\":\"operator\"");

        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        try {
            org.springframework.data.redis.core.StringRedisTemplate redis =
                    new org.springframework.data.redis.core.StringRedisTemplate(f);
            redis.afterPropertiesSet();
            String counterKey = redis.keys("{" + tag + "}:limitrule:*").iterator().next();
            // B3/B4 through the real context and JDBC mapping: the evidence report and the held list are readable by
            // the operator only
            ResponseEntity<String> report = admin.getForEntity(base + "/evidence", String.class);
            assertThat(report.getStatusCode()).as(report.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(report.getBody()).contains(counterKey).contains("\"generation\":1").contains("\"status\":");
            assertThat(rest.getForEntity(base + "/evidence", String.class).getStatusCode())
                    .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
            assertThat(admin.getForEntity("http://localhost:" + port + "/admin/budget/trust/no-such-tag/evidence",
                    String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(admin.getForEntity("http://localhost:" + port + "/admin/budget/held", String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
            ResponseEntity<String> attested = admin.postForEntity(base + "/attest", java.util.Map.of(
                    "expected_generation", 1, "evidence_ref", "invoice shows 0.20 spent",
                    "balances", java.util.Map.of(counterKey, 200_000L)), String.class);
            assertThat(attested.getStatusCode()).as(attested.getBody()).isEqualTo(HttpStatus.OK);
            assertThat(chat("gpt-e2e-a", "op-fence-3-" + orgId, 50).getStatusCode())
                    .as("0.20 corrected + 0.10 > 0.25: the corrected balance is enforced").isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        } finally {
            f.destroy();
        }
    }

    @Test
    void aStreamingBudgetRefusalBeforeContentHasAnErrorHttpStatus() {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "0.00001")));
        seedBudgetRule(key, "0.00001");
        var response = chat("gpt-e2e-a", "stream-budget-refusal", 50, true);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(response.getBody()).contains("budget_exhausted");
    }

    /**
     * Mixed-workload smoke 2 (16 September): 42 streams refused inside the stream pipeline before any provider stream
     * started (503 budget_recovering while the counter recovered at startup) wrote NO request row, while the same
     * refusal of a synchronous request writes one through the exception handler. A refusal raised inside the stream
     * is delivered in-band, so the handler never sees it, and doFinally wrote a row only once a provider stream had
     * started. Every request writes exactly one request row: uncharged, with the status the client received.
     */
    @Test
    void aStreamRefusedBeforeAnyProviderStreamWritesItsOneRequestRow() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "0.00001")));
        seedBudgetRule(key, "0.00001");
        var response = chat("gpt-e2e-a", "stream-refusal-row-" + key, 50, true);
        assertThat(response.getStatusCode().isError()).as("a refusal, never a 200").isTrue();

        List<dev.pointsman.gateway.tenancy.UsageEvent> rows = List.of();
        long deadline = System.currentTimeMillis() + 8_000;
        while (rows.isEmpty() && System.currentTimeMillis() < deadline) {
            rows = usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
            if (rows.isEmpty()) Thread.sleep(100);
        }
        Thread.sleep(500);   // a second row, if one were written, has time to land
        rows = usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
        assertThat(rows).as("exactly one request row for the refused stream").hasSize(1);
        var row = rows.get(0);
        assertThat(row.getStatus()).as("the status the client received").isEqualTo(response.getStatusCode().value());
        assertThat(row.getCostUsd()).isEqualByComparingTo("0");
        assertThat(row.getRequestId()).as("it carries the request's identity").isNotNull();
    }

    @Autowired
    dev.pointsman.gateway.tenancy.UsageJournal journal;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    /**
     * Bounded-journal round (28 September 2026): a stream refused because the journal's I/O queue is full is a 503
     * accounting_unavailable before any provider send, like its synchronous twin. That is not a settlement failure
     * (nothing was dispatched, nothing is left to settle), so it must not count as one or log one stack trace per refused
     * stream. Follow-up 3 (Codex ruling on e5bf16e1): its optional failure row - a new journal identity - is no longer
     * attempted at all (it used to be refused, or, when a place had freed, admitted and left waiting for storage), so the
     * journal sees exactly ONE admission refusal for the request: its intent.
     */
    @Test
    void aStreamRefusedByASaturatedJournalIsA503BeforeAnySendAndNotASettlementFailure() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "10")));
        stubModel("gpt-e2e-a");
        String marker = "stream-io-saturated-" + key;
        var refused = meters.counter("gateway.usage.journal.admission_refused", "reason", "io_saturated");
        var settlementFailures = meters.counter("gateway.stream.settlement.failures");
        double refusedBefore = refused.count(), failuresBefore = settlementFailures.count();
        ResponseEntity<String> response;
        try (var saturated = dev.pointsman.gateway.tenancy.JournalSaturation.saturate(journal)) {
            response = chat("gpt-e2e-a", marker, 50, true);
            // the request's own intent is refused; then its stream settlement completes WITHOUT a failure-row attempt
            long deadline = System.currentTimeMillis() + 10_000;
            while (refused.count() - refusedBefore < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20);
            var outstanding = meters.find("gateway.requests.accepted_outstanding").gauge();
            while (outstanding != null && outstanding.value() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertThat(outstanding == null ? 0 : outstanding.value()).as("the refused stream's settlement finished").isZero();
            assertThat(refused.count() - refusedBefore).as("only the intent was refused: no failure-row attempt")
                    .isEqualTo(1);
        }
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).contains("accounting_unavailable");
        assertThat(settlementFailures.count()).as("a refusal is not a settlement failure").isEqualTo(failuresBefore);
        openAiMock.verify(0, com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker)));
        assertThat(dispatchRows.findAll().stream().filter(d -> key.equals(d.getApiKeyId())).toList())
                .as("no send was recorded for it").isEmpty();
    }

    /** R8: forces a cache hit inside one test; every other test sees the real cache (the spy is reset after each test). */
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    dev.pointsman.gateway.cache.CacheService cacheSpy;

    @Autowired
    com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    /**
     * Bounded-journal round, R8 (l7bj-1): a cache hit's ledger row is the request's FIRST journal record. Refused at
     * journal admission AFTER the admission had settled, it stranded the request's reservation (manifest rows left
     * ADMITTED) and answered 503 while announcing X-Cache: HIT. The hit now secures its journal identity before it is
     * announced or settled: a refusal is a clean 503 accounting_unavailable, with no hit header and no cache row, and
     * the admission's model reservation is released (the counter returns to zero).
     */
    @Test
    void aCacheHitRefusedByASaturatedJournalIsAClean503AndReleasesItsReservation() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "10")));
        UUID ruleId = seedModelCostRule(key, "gpt-e2e-a");
        String marker = "cache-hit-io-saturated-" + key;
        var cached = objectMapper.readValue("""
                {"id":"c1","object":"chat.completion","created":1700000000,"model":"gpt-e2e-a",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""",
                dev.pointsman.gateway.api.dto.ChatCompletionResponse.class);
        org.mockito.Mockito.doReturn(dev.pointsman.gateway.cache.CacheResult.l2(dev.pointsman.gateway.cache.Modality.TEXT, 1.0, cached))
                .when(cacheSpy).lookup(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());   // this test only: the spy is reset after each test

        ResponseEntity<String> healthyHit = chat("gpt-e2e-a", marker, 100);
        assertThat(healthyHit.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healthyHit.getHeaders().getFirst("X-Cache")).as("a genuine hit").isEqualTo("HIT-L2");

        var refused = meters.counter("gateway.usage.journal.admission_refused", "reason", "io_saturated");
        double refusedBefore = refused.count();
        ResponseEntity<String> hit;
        try (var saturated = dev.pointsman.gateway.tenancy.JournalSaturation.saturate(journal)) {
            hit = chat("gpt-e2e-a", marker, 100);
        }
        assertThat(refused.count() - refusedBefore).as("the hit's identity was refused").isGreaterThanOrEqualTo(1);
        assertThat(hit.getStatusCode().value()).isEqualTo(503);
        assertThat(hit.getBody()).contains("accounting_unavailable");
        assertThat(hit.getHeaders().getFirst("X-Cache")).as("a refused hit is not announced as a hit").isNull();
        long counter = -1;
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && (counter = sumCostCounters(ruleId.toString())) != 0) Thread.sleep(50);
        assertThat(counter).as("hits cost nothing: the refused hit's model reservation is released").isZero();
        deadline = System.currentTimeMillis() + 8_000;
        while (System.currentTimeMillis() < deadline && usageEvents.findAll().stream()
                .noneMatch(e -> key.equals(e.getApiKeyId()) && e.isCacheHit())) Thread.sleep(100);
        Thread.sleep(1_500);   // a second cache row, if one were written, has time to land
        assertThat(usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId()) && e.isCacheHit()).count())
                .as("one cache row: the healthy hit's; none for the refused hit").isEqualTo(1);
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
        LedgerBudgetOracle oracle = new LedgerBudgetOracle(usageEvents, ruleRepo, java.time.Clock.systemUTC(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertThat(oracle.withinBudget(bundle, dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(bundle.appId(), bundle.orgId()).path(), "gpt-e2e-a", new BigDecimal("0.10"))).isFalse();  // 0.20+0.10 > 0.25
        assertThat(oracle.withinBudget(bundle, dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(bundle.appId(), bundle.orgId()).path(), "gpt-e2e-a", new BigDecimal("0.01"))).isTrue();   // 0.20+0.01 < 0.25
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
        LedgerBudgetOracle oracle = new LedgerBudgetOracle(usageEvents, ruleRepo, java.time.Clock.systemUTC(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertThat(oracle.withinBudget(bundle, dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(bundle.appId(), bundle.orgId()).path(), "gpt-e2e-b", new BigDecimal("0.10"))).isFalse();
        assertThat(oracle.withinBudget(bundle, dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(bundle.appId(), bundle.orgId()).path(), "gpt-e2e-b", new BigDecimal("0.01"))).isTrue();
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

    // ── gb1 (12 Nov 2026): a group's shared spend cap is reserved at its members' prices ────────
    // Each case: a FRESH key and rule; sends counted at the provider by the request's own marker and model; the ledger
    // (usage_events) and the key's cost counter read after the request settles. No case here makes the provider FAIL: every
    // model in this class is one "openai" provider with one breaker, and a failing case would open it for the cases after
    // it. Fallback to a differently priced member is exercised in the full-stack matrix, one provider per arm.

    private UUID gbKey(String cap) {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, cap)));
        seedBudgetRule(key, cap);
        return key;
    }

    private long gbSends(String marker, String model) {
        return openAiMock.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                        urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker)))
                .stream().filter(r -> r.getBodyAsString().contains("\"" + model + "\"")).count();
    }

    /** The key's shared cost counter, once it stops moving (settlement runs at the request's exits). */
    private long gbCounter(UUID key, long expected) throws InterruptedException {
        String ruleId = dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", key).toString();
        long deadline = System.currentTimeMillis() + 5_000;
        long value = sumCostCounters(ruleId);
        while (value != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            value = sumCostCounters(ruleId);
        }
        return value;
    }

    private BigDecimal gbSpend(UUID key) throws InterruptedException {
        Thread.sleep(700);   // the async ledger writer
        BigDecimal spent = usageEvents.sumCostByApiKeyIdSince(key, Instant.EPOCH);
        return spent == null ? BigDecimal.ZERO : spent;
    }

    private static String gbBody(String model) {
        return """
                {"id":"c1","object":"chat.completion","created":1700000000,"model":"%s",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""".formatted(model);
    }

    @Test
    void gb1AGroupWhoseOnlyMemberExceedsTheCapIsRefusedWithNothingSent() throws Exception {
        UUID key = gbKey("0.50");
        stubModel("gpt-e2e-dear");
        String marker = "gb1-dear-sync-" + key;
        ResponseEntity<String> r = chat("grp-gb-dear", marker, 50);
        assertThat(r.getStatusCode()).as("USD 0.50 cap, member estimate about USD 6: the defect sent and served this")
                .isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(r.getBody()).contains("budget_exhausted");
        assertThat(gbSends(marker, "gpt-e2e-dear")).as("no provider send").isZero();
        assertThat(gbSpend(key)).as("no charge").isEqualByComparingTo("0");
        assertThat(gbCounter(key, 0)).as("no hold left on the shared cap").isZero();
    }

    @Test
    void gb1AStreamedGroupRequestOverTheCapIsRefusedWithNothingSent() throws Exception {
        UUID key = gbKey("0.50");
        String marker = "gb1-dear-stream-" + key;
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                + "\"model\":\"gpt-e2e-dear\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},"
                                + "\"finish_reason\":null}]}\n\ndata: [DONE]\n\n")));
        ResponseEntity<String> r = chat("grp-gb-dear", marker, 50, true);
        assertThat(gbSends(marker, "gpt-e2e-dear")).as("the defect streamed this from the provider").isZero();
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(r.getBody()).contains("budget_exhausted");
        assertThat(gbSpend(key)).isEqualByComparingTo("0");
        assertThat(gbCounter(key, 0)).isZero();
    }

    @Test
    void gb1ADirectRequestForTheDearModelIsRefusedAsBefore() throws Exception {
        UUID key = gbKey("0.50");
        stubModel("gpt-e2e-dear");
        String marker = "gb1-dear-direct-" + key;
        ResponseEntity<String> r = chat("gpt-e2e-dear", marker, 50);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(gbSends(marker, "gpt-e2e-dear")).isZero();
        assertThat(gbCounter(key, 0)).isZero();
    }

    @Test
    void gb1AnUnaffordableFirstChoiceLeavesTheAffordableMember() throws Exception {
        UUID key = gbKey("0.50");
        stubModel("gpt-e2e-a");
        String marker = "gb1-mixed-" + key;
        ResponseEntity<String> r = chat("grp-gb-mixed", marker, 50);
        assertThat(r.getStatusCode()).as("the cheap member still serves").isEqualTo(HttpStatus.OK);
        assertThat(gbSends(marker, "gpt-e2e-dear")).isZero();
        assertThat(gbSends(marker, "gpt-e2e-a")).isEqualTo(1);
        awaitApiKeySpend(key, new BigDecimal("0.10"));
        assertThat(gbCounter(key, 100_000)).as("settled once, to the served member's actual cost").isEqualTo(100_000);
    }

    @Test
    void gb1TwoConcurrentGroupRequestsCannotBothHoldABalanceThatCoversOne() throws Exception {
        UUID key = gbKey("0.30");
        String marker = "gb1-conc-" + key;
        // A fresh key's counter tag is activated by its FIRST reserve; two simultaneous first requests race that activation
        // and one is refused 503 budget_recovering (attempt 2 red run). Warm it with a request the cap refuses: no spend.
        assertThat(chat("gpt-e2e-dear", marker + "-warm", 50).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(gbBody("gpt-e2e-mid")).withFixedDelay(1500)));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        List<Integer> statuses;
        try {
            var first = pool.submit(() -> chat("grp-gb-mid", marker + "-1", 50));
            var second = pool.submit(() -> chat("grp-gb-mid", marker + "-2", 50));
            statuses = java.util.stream.Stream.of(first.get(), second.get())
                    .map(e -> e.getStatusCode().value()).sorted().toList();
        } finally {
            pool.shutdownNow();
        }
        assertThat(statuses).as("USD 0.30 holds one estimate of about USD 0.19, never two").containsExactly(200, 402);
        assertThat(gbSends(marker, "gpt-e2e-mid")).isEqualTo(1);
        awaitApiKeySpend(key, new BigDecimal("0.30"));
        assertThat(gbCounter(key, 300_000)).isEqualTo(300_000);
    }

    // ── gb2 (12 Nov 2026): review findings on gb1 - a session halt on a multi-price group, and a policy substitution
    // (a DEGRADE rule) into a mixed-price group. grp-gb-mixed = [gpt-e2e-dear $100/1k, gpt-e2e-a $1/1k], priority order,
    // so its first attempt is a PRICE PROBE at the dear level (about USD 6 for these requests) and its last is gpt-e2e-a
    // (about USD 0.06). Real-time window refill and halt expiry are exercised in the full-stack matrix.

    private void seedRule(dev.pointsman.gateway.core.limit.LimitRule rule) {
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(rule));
        ruleSnapshot.reload();
    }

    /** Per (credential, session): {@code budget} requests a minute, then the SESSION halts for ten minutes. */
    private void seedSessionHaltRule(UUID key, String budget) {
        seedRule(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.nameUUIDFromBytes(("gb2-halt-" + key).getBytes()),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, key.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SESSION),
                dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(budget),
                new dev.pointsman.gateway.core.limit.LimitWindow(dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING,
                        1, dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                dev.pointsman.gateway.core.limit.LimitAction.HALT_SESSION,
                dev.pointsman.gateway.core.limit.LimitAttribute.SESSION, java.time.Duration.ofMinutes(10)));
    }

    /** The key's daily spend cap as a COST rule that HALTS THE SESSION when crossed (instead of the plain BLOCK). */
    private void seedBudgetHaltRule(UUID key, String budgetUsd) {
        seedRule(new dev.pointsman.gateway.core.limit.LimitRule(
                dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", key),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, key.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal(budgetUsd),
                new dev.pointsman.gateway.core.limit.LimitWindow(dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR,
                        1, dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(java.time.ZoneId.of("UTC"),
                                java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.HALT_SESSION,
                dev.pointsman.gateway.core.limit.LimitAttribute.SESSION, java.time.Duration.ofMinutes(10)));
    }

    /** Requests for {@code model} by this key: {@code budget} a minute, then DEGRADE to {@code target}. */
    private void seedDegradeRule(UUID key, String model, String budget, String target) {
        seedRule(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.nameUUIDFromBytes(("gb2-degrade-" + key).getBytes()),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, key.toString(),
                        dev.pointsman.gateway.core.limit.LimitAttribute.MODEL, model),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(budget),
                new dev.pointsman.gateway.core.limit.LimitWindow(dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING,
                        1, dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                dev.pointsman.gateway.core.limit.LimitAction.DEGRADE,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null, target));
    }

    /** One request's own stub: its marker answers as {@code model}, synchronous or streamed. */
    private void gbStub(String marker, String model, boolean streaming) {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(marker))
                .atPriority(1)
                .willReturn(streaming
                        ? aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                                .withBody("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},"
                                        + "\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{},"
                                        + "\"finish_reason\":\"stop\"}]}\n\n"
                                        + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"" + model + "\",\"choices\":[],\"usage\":{\"prompt_tokens\":40,"
                                        + "\"completion_tokens\":60,\"total_tokens\":100}}\n\ndata: [DONE]\n\n")
                        : aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(gbBody(model))));
    }

    private ResponseEntity<String> chatSession(String model, String content, String session, boolean streaming) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("budget-key"));
        headers.set("X-Session-Id", session);
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content
                + "\"}],\"max_tokens\":50,\"stream\":" + streaming + "}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    @Test
    void gb2ARateHaltCrossedAtAGroupsPriceProbeHoldsTheSession() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "0")));
        seedSessionHaltRule(key, "1");
        String m = "gb2-halt-" + key;
        for (String n : new String[] {"-1", "-2", "-3", "-4"}) {
            gbStub(m + n, "gpt-e2e-dear", false);
        }
        assertThat(chatSession("grp-gb-mixed", m + "-1", "s-a", false).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> crossing = chatSession("grp-gb-mixed", m + "-2", "s-a", false);
        assertThat(crossing.getStatusCode()).as("the crossing happens at the dear level's probe").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(crossing.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(crossing.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("the crossing halts the session: its hint is the full halt (gb1 wrote no halt)").isEqualTo("600");

        ResponseEntity<String> halted = chatSession("grp-gb-mixed", m + "-3", "s-a", false);
        assertThat(halted.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(halted.getHeaders().getFirst("X-RateLimit-Dimension"))
                .as("refused by the standing halt, not by the rate counter").isEqualTo("session");

        assertThat(chatSession("grp-gb-mixed", m + "-4", "s-b", false).getStatusCode())
                .as("another session of the same key proceeds").isEqualTo(HttpStatus.OK);
        assertThat(gbSends(m + "-2", "gpt-e2e-dear") + gbSends(m + "-2", "gpt-e2e-a")
                + gbSends(m + "-3", "gpt-e2e-dear") + gbSends(m + "-3", "gpt-e2e-a")).as("no send for a refusal").isZero();
        awaitApiKeySpend(key, new BigDecimal("20.00"));   // two served dear requests at USD 10 each; refusals charge nothing
    }

    @Test
    void gb2ABudgetOnlyProbeRefusalLeavesTheCheapMemberAndHaltsNothing() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(keyBudget(key, "0.50")));
        seedBudgetHaltRule(key, "0.50");
        String m = "gb2-budget-probe-" + key;
        gbStub(m + "-1", "gpt-e2e-a", false);
        gbStub(m + "-2", "gpt-e2e-a", false);
        ResponseEntity<String> first = chatSession("grp-gb-mixed", m + "-1", "s-a", false);
        assertThat(first.getStatusCode()).as("the dear probe is refused for money only; the cheap member serves")
                .isEqualTo(HttpStatus.OK);
        ResponseEntity<String> second = chatSession("grp-gb-mixed", m + "-2", "s-a", false);
        assertThat(second.getStatusCode()).as("the same session is NOT halted by a harmless price probe")
                .isEqualTo(HttpStatus.OK);
        assertThat(gbSends(m, "gpt-e2e-dear")).isZero();
        assertThat(gbSends(m, "gpt-e2e-a")).isEqualTo(2);
        awaitApiKeySpend(key, new BigDecimal("0.20"));
        assertThat(gbCounter(key, 200_000)).as("settled once per request, to the served member's actual cost")
                .isEqualTo(200_000);
    }

    private void gb2DegradeIntoTheMixedGroup(boolean streaming) throws Exception {
        UUID key = gbKey("0.50");
        seedDegradeRule(key, "gpt-e2e-b", "1", "grp-gb-mixed");
        String m = "gb2-degrade-" + (streaming ? "stream-" : "sync-") + key;
        gbStub(m + "-1", "gpt-e2e-b", false);
        gbStub(m + "-2", "gpt-e2e-a", streaming);
        assertThat(chat("gpt-e2e-b", m + "-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // USD 0.10, 0.40 left

        ResponseEntity<String> r = chat("gpt-e2e-b", m + "-2", 50, streaming);
        assertThat(r.getHeaders().getFirst("X-Degraded")).as("the substitution path was taken")
                .startsWith("gpt-e2e-b->grp-gb-mixed");
        assertThat(r.getStatusCode()).as("the balance covers gpt-e2e-a, not gpt-e2e-dear: the affordable member serves")
                .isEqualTo(HttpStatus.OK);
        assertThat(gbSends(m + "-2", "gpt-e2e-dear")).as("the dear member is never dispatched").isZero();
        assertThat(gbSends(m + "-2", "gpt-e2e-a")).isEqualTo(1);
        awaitApiKeySpend(key, new BigDecimal("0.20"));
        assertThat(gbCounter(key, 200_000)).as("the shared counter settles once, to the actual price").isEqualTo(200_000);
    }

    @Test
    void gb2ADegradeIntoAMixedGroupServesTheAffordableMember() throws Exception {
        gb2DegradeIntoTheMixedGroup(false);
    }

    @Test
    void gb2ADegradeIntoAMixedGroupStreamsFromTheAffordableMember() throws Exception {
        gb2DegradeIntoTheMixedGroup(true);
    }

    @Test
    void gb2ADegradeIntoAGroupNoMemberOfWhichFitsIsRefusedBeforeDispatch() throws Exception {
        // Attempt 1 requested gpt-e2e-b with USD 0.02 left: its OWN estimate was refused first (a crossed block outranks a
        // degrade), so the substitution never ran. Here the requested model (gpt-e2e-a, about USD 0.06) fits what is left
        // and every member of the substitute (gpt-e2e-dear about USD 6, gpt-e2e-mid about USD 0.19) does not.
        UUID key = gbKey("0.25");
        seedDegradeRule(key, "gpt-e2e-a", "1", "grp-gb-dearmid");
        String m = "gb2-degrade-none-" + key;
        gbStub(m + "-1", "gpt-e2e-a", false);
        gbStub(m + "-2", "gpt-e2e-mid", false);
        assertThat(chat("gpt-e2e-a", m + "-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);   // USD 0.10, 0.15 left
        ResponseEntity<String> r = chat("gpt-e2e-a", m + "-2", 50);
        assertThat(r.getHeaders().getFirst("X-Degraded")).as("the substitution path was taken")
                .startsWith("gpt-e2e-a->grp-gb-dearmid");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(gbSends(m + "-2", "gpt-e2e-dear") + gbSends(m + "-2", "gpt-e2e-mid")
                + gbSends(m + "-2", "gpt-e2e-a")).isZero();
        awaitApiKeySpend(key, new BigDecimal("0.10"));
        assertThat(gbCounter(key, 100_000)).as("no hold left by the refusal").isEqualTo(100_000);
    }

    @Test
    void gb2ADegradeIntoAGroupWhoseCheapMemberIsNotPermittedIsRefusedBeforeDispatch() throws Exception {
        UUID key = UUID.randomUUID();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, null, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of("gpt-e2e-b", "gpt-e2e-dear"))));
        seedBudgetRule(key, "0.50");
        seedDegradeRule(key, "gpt-e2e-b", "1", "grp-gb-mixed");
        String m = "gb2-degrade-denied-" + key;
        gbStub(m + "-1", "gpt-e2e-b", false);
        gbStub(m + "-2", "gpt-e2e-a", false);
        assertThat(chat("gpt-e2e-b", m + "-1", 50).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> r = chat("gpt-e2e-b", m + "-2", 50);
        assertThat(r.getStatusCode()).as("only the dear member is permitted, and it is unaffordable")
                .isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(gbSends(m + "-2", "gpt-e2e-dear") + gbSends(m + "-2", "gpt-e2e-a")).isZero();
        awaitApiKeySpend(key, new BigDecimal("0.10"));
        assertThat(gbCounter(key, 100_000)).isEqualTo(100_000);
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

    /**
     * M-LEDGER-REPRODUCES-COUNTER: measurement 2 from the multi-instance design, kept as an
     * invariant rather than run once and discarded.
     *
     * <p><b>What decision this carries.</b> Section 7 of that design rules that the hash-tag
     * migration re-seeds calendar cost counters from {@code usage_events} rather than dual-reading
     * through a transition window, on the reasoning that the ledger is authoritative for spend and
     * the same re-seed path that recovers a counter after an outage also migrates it. <b>That is
     * only sound if the ledger actually reproduces the counter.</b> If they drift, re-keying wipes
     * every tenant's month-to-date spend and rebuilds it wrong, which is billing-adjacent.
     *
     * <p>It stays in the estate rather than being a one-off measurement because the property has to
     * keep holding. A migration plan that was true in August and false in October is worse than one
     * that was never checked, since nobody would re-check it.
     *
     * <p><b>THE TOLERANCE, STATED BEFORE MEASURING</b> so the answer is not "close enough" decided
     * by whoever reads the output. The counter holds integer MICRO-dollars; the ledger holds
     * NUMERIC dollars. Converting the ledger sum to micros, they must agree to within ONE MICRO PER
     * REQUEST - that is the most rounding can account for. A drift proportional to spend rather
     * than to request count is a different finding entirely and means the re-seed is unsound.
     *
     * <p><b>The traffic deliberately includes failures</b>, because a reserve-then-reconcile design
     * drifts most plausibly where a request reserved and then did not complete. The ledger records
     * what was spent; the counter records what was reserved and then corrected. A provider error
     * refunds the counter to zero (ChatCompletionsController line 649); if the ledger were to write
     * a row for that request anyway, the two would part company on exactly the path nobody watches.
     */
    @Test
    void theLedgerReproducesTheCostCounterWithinRounding() throws Exception {
        UUID key = UUID.fromString("66666666-6666-6666-6666-666666666666");
        IdentityBundle bundle = keyBudget(key, "50.00");
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        seedBudgetRule(key, "50.00");
        stubModel("gpt-e2e-a");

        int succeeded = 0;
        for (int i = 0; i < 4; i++) {
            if (chat("gpt-e2e-a", "ledger-ok-" + i, 50).getStatusCode() == HttpStatus.OK) {
                succeeded++;
            }
        }
        // A request that reserves and then fails at the provider: the drift case.
        openAiMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                        com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching("/v1/chat/completions"))
                .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(500)));
        chat("gpt-e2e-a", "ledger-fail-1", 50);
        chat("gpt-e2e-a", "ledger-fail-2", 50);

        // Deterministic: this test's models bill $1/1k in and out, and the stub answers 100 tokens,
        // so each successful request is exactly $0.10. The two failed requests must contribute
        // nothing - that is half of what this test is checking.
        awaitApiKeySpend(key, new BigDecimal("0.40"));
        BigDecimal ledgerDollars = usageEvents.sumCostByApiKeyIdSince(key, Instant.EPOCH);
        long ledgerMicros = ledgerDollars.movePointRight(6).longValue();
        // Scoped to THIS key's rule. The Redis container is shared by every test method in this
        // class, so summing all limitrule:* keys picks up their counters too - which it did on the
        // first run and read as a 75 percent drift until the numbers were traced back to the other
        // tests' spend. A measurement that indicts a design needs checking before it is believed.
        String ruleId = dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", key)
                .toString();
        long counterMicros = sumCostCounters(ruleId);

        System.out.printf("%n[measurement-2] ledger = %d micros, counter = %d micros, delta = %d "
                + "(%d successful requests, 2 provider failures)%n",
                ledgerMicros, counterMicros, counterMicros - ledgerMicros, succeeded);

        assertThat(Math.abs(counterMicros - ledgerMicros))
                .as("the ledger must reproduce the cost counter to within one micro per request, or "
                        + "the hash-tag migration cannot re-seed counters from usage_events and "
                        + "section 7 of the multi-instance design needs a dual-read instead. "
                        + "ledger=%d counter=%d", ledgerMicros, counterMicros)
                .isLessThanOrEqualTo(succeeded + 2L);
    }

    /** Every calendar cost counter in the store. They are plain string keys holding micros; the
     *  rpm/tpm counters are hashes under a different prefix, so type alone separates them. */
    private long sumCostCounters(String ruleId) {
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        org.springframework.data.redis.core.StringRedisTemplate t =
                new org.springframework.data.redis.core.StringRedisTemplate(f);
        t.afterPropertiesSet();
        long total = 0;
        // The leading "*" spans the hash tag. Counter keys carry a "{tag}:" prefix so one reserve
        // call's keys share a Cluster slot, and the tag is not this assertion's business - what is
        // asserted is that the ledger reproduces whatever counters exist, whatever they are named.
        for (String k : t.keys("*limitrule:" + ruleId + "*")) {
            String v = t.opsForValue().get(k);          // null for a hash-typed key
            if (v != null) {
                try {
                    total += Long.parseLong(v.trim());
                } catch (NumberFormatException notACounter) {
                    // not a micros counter; skip
                }
            }
        }
        f.destroy();
        return total;
    }

    private ResponseEntity<String> chat(String model, String content, int maxTokens) {
        return chat(model, content, maxTokens, false);
    }

    private ResponseEntity<String> chat(String model, String content, int maxTokens, boolean streaming) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("budget-key"));
        // Unique content per request → a cache miss → the provider is actually called and spend recorded.
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content
                + "\"}],\"max_tokens\":" + maxTokens + ",\"stream\":" + streaming + "}";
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
