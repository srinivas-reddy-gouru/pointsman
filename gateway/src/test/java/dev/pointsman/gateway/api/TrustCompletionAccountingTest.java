package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.routing.ModelRouter;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.CostObjectiveScope;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Trust completion (20 October 2026) through the REAL controller, settlement and stores: Postgres with the migrations
 * and DB-truth registry rows (declared cache rates), a real Redis counter store, the durable journal, the reservation
 * manifest and transaction-first settlement; an organisation key with a cost rule and a concurrency limit of ONE.
 *
 * <ul>
 *   <li>AO-R1: the controller's cost-sampler observation (sync and SSE) takes no priced update from untrusted usage;</li>
 *   <li>AO-R2: an untrusted usage settles at no less than the attempt's reserved MONEY, compared in exact micros on the
 *       reservation manifest, the ledger row and the dispatch; trusted discounts and overruns settle as reported;</li>
 *   <li>AO-R3: a usage split across two {@code data:} lines of one event is audited like a single-line one;</li>
 *   <li>PF-AO-1: a response naming a model the deployment does not accept is unverified at the dispatched tariff;</li>
 *   <li>PF-AO-2: a stream that ends badly after its first byte keeps HTTP 200 and records its terminal outcome.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TrustCompletionAccountingTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String GPT = "gpt-trust-b";
    static final String HAIKU = "claude-haiku-5-5";
    static final String CACHED = "claude-cache-5-5";
    /** Registered, and dearer than anything the requests ask for: a provider naming it must not pick its tariff. */
    static final String EXPENSIVE = "claude-opus-expensive-9";
    static final int MAX_TOKENS = 100;
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws java.io.IOException {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        var journal = java.nio.file.Files.createTempDirectory("pointsman-trust-completion-journal-");
        registry.add("pointsman.usage.journal-directory", journal::toString);
        registry.add("pointsman.budget.manifest.enabled", () -> "true");
        registry.add("pointsman.budget.reconcile.apply-enabled", () -> "true");
        registry.add("pointsman.budget.reconcile.transaction-first", () -> "true");
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.ratelimit.budget.price-per-1k-tokens", () -> "1.0");
        for (String m : List.of(GPT, HAIKU, CACHED)) {
            registry.add("pointsman.pricing.models." + m + ".input-per-1k", () -> "1.0");
            registry.add("pointsman.pricing.models." + m + ".output-per-1k", () -> "2.0");
        }
        registry.add("pointsman.pricing.models." + EXPENSIVE + ".input-per-1k", () -> "15.0");
        registry.add("pointsman.pricing.models." + EXPENSIVE + ".output-per-1k", () -> "75.0");
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired UsageEventRepository usageEvents;
    @Autowired JdbcTemplate jdbc;
    @Autowired ModelRegistry modelRegistry;
    @Autowired ChatCompletionsController controller;
    @Autowired(required = false) QualityCostSelector costSampler;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    @MockitoBean IdentityResolver identityResolver;
    @MockitoSpyBean ModelRouter routerSpy;
    @MockitoSpyBean dev.pointsman.gateway.cache.CacheService cacheSpy;

    private static volatile boolean rowsSeeded;

    /** DB-truth registry rows: the declared cache rates exist only on a model row (V37). */
    @BeforeEach
    void seedRegistryRows() {
        if (rowsSeeded) {
            return;
        }
        upsertModel(GPT, "openai", "1.0", "2.0", null, null);
        upsertModel(HAIKU, "anthropic", "1.0", "2.0", null, null);
        upsertModel(CACHED, "anthropic", "1.0", "2.0", "0.1", "1.25");
        upsertModel(EXPENSIVE, "anthropic", "15.0", "75.0", null, null);
        modelRegistry.reload();
        rowsSeeded = true;
    }

    private void upsertModel(String id, String providerName, String in, String out, String read, String write) {
        jdbc.update("insert into models (model_id, provider_id, input_per_1k, output_per_1k, cache_read_per_1k, "
                        + "cache_write_per_1k, context_window, max_output, enabled) "
                        + "values (?, (select id from providers where name = ?), ?, ?, ?, ?, 200000, 8192, true)",
                id, providerName, new BigDecimal(in), new BigDecimal(out),
                read == null ? null : new BigDecimal(read), write == null ? null : new BigDecimal(write));
    }

    // ── native fixtures ──────────────────────────────────────────────────────────────────────────────────

    static final String REASONING = "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,"
            + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}";
    static final String VALID = "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}";
    /** The review's AO-R2 example: invalid (negative output), with a cache read the reinterpretation keeps. */
    static final String DISCOUNTED = "{\"input_tokens\":0,\"output_tokens\":-1,\"cache_read_input_tokens\":40}";

    // ── AO-R1: the controller's cost-sampler observation ──────────────────────────────────────────────────────

    @Test
    @DisplayName("AO-R1 sync: an untrusted usage reaches the cost sampler as reliability only, a valid one is priced")
    void costSamplerSync() throws Exception {
        QualityCostSelector sampler = withSampler();
        try {
            String scope = costScope(false, "ao-r1-sync");
            Tenant t = tenant("r1-sync");
            stubChatSync(t.marker(), GPT, REASONING);
            assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
            awaitRows(t.key(), 1);
            QualityCostSelector.ArmView a = only(sampler, scope);
            assertThat(a.pricedUpdates()).as("no priced update from an untrusted booking").isZero();
            assertThat(a.reliabilityUpdates()).isEqualTo(1);
            Tenant v = tenant("r1-sync-valid");
            stubChatSync(v.marker(), GPT, VALID);
            assertThat(chat(GPT, v.marker(), false).getStatusCode().value()).isEqualTo(200);
            awaitRows(v.key(), 1);
            assertThat(only(sampler, scope).pricedUpdates()).as("a trusted report is still priced").isEqualTo(1);
        } finally {
            restore();
        }
    }

    @Test
    @DisplayName("AO-R1 SSE: an untrusted streamed usage reaches the cost sampler as reliability only")
    void costSamplerStream() throws Exception {
        QualityCostSelector sampler = withSampler();
        try {
            String scope = costScope(true, "ao-r1-sse");
            Tenant t = tenant("r1-sse");
            stubChatStream(t.marker(), GPT, REASONING);
            assertThat(chat(GPT, t.marker(), true).getBody()).contains("[DONE]");
            awaitRows(t.key(), 1);
            long end = System.currentTimeMillis() + 5_000;
            while (sampler.arms(scope).isEmpty() && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
            QualityCostSelector.ArmView a = only(sampler, scope);
            assertThat(a.pricedUpdates()).isZero();
            assertThat(a.reliabilityUpdates()).isEqualTo(1);
        } finally {
            restore();
        }
    }

    // ── AO-R2: money, not only tokens ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AO-R2 sync: an untrusted discounted cache read settles at no less than the reserved money")
    void discountedCacheSync() throws Exception {
        Tenant t = tenant("r2-sync");
        stubMessagesSync(t.marker(), CACHED, DISCOUNTED);
        assertThat(chat(CACHED, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        assertMoneyFloor(t);
    }

    @Test
    @DisplayName("AO-R2 SSE: the same discounted cache read on a stream settles at no less than the reserved money")
    void discountedCacheStream() throws Exception {
        Tenant t = tenant("r2-sse");
        stubMessagesStream(t.marker(), CACHED, "{\"input_tokens\":0,\"output_tokens\":1,\"cache_read_input_tokens\":40}",
                "{\"output_tokens\":-1}");
        assertThat(chat(CACHED, t.marker(), true).getStatusCode().value()).isEqualTo(200);
        assertMoneyFloor(t);
    }

    @Test
    @DisplayName("AO-R2: an untrusted mixed read/write usage settles at no less than the reserved money")
    void mixedReadWriteUntrusted() throws Exception {
        Tenant t = tenant("r2-mixed");
        stubMessagesSync(t.marker(), CACHED,
                "{\"input_tokens\":0,\"output_tokens\":-1,\"cache_read_input_tokens\":40,\"cache_creation_input_tokens\":10}");
        assertThat(chat(CACHED, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        assertMoneyFloor(t);
    }

    @Test
    @DisplayName("AO-R2: an untrusted cache-write premium is a known higher liability and is kept")
    void premiumWriteKept() throws Exception {
        Tenant t = tenant("r2-premium");
        stubMessagesSync(t.marker(), CACHED, "{\"input_tokens\":5,\"output_tokens\":-1,\"cache_creation_input_tokens\":200}");
        assertThat(chat(CACHED, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("ESTIMATED");
        // 5 uncached x 1.0 + 200 written x 1.25 + 100 (the output reservation) x 2.0, per 1000
        assertThat(b.row().getCostUsd()).isEqualByComparingTo("0.455000");
        assertThat(b.settledMicros()).isEqualTo(455_000L).isGreaterThanOrEqualTo(b.reservedMicros());
        assertThat(b.dispatchCost()).isEqualByComparingTo(b.row().getCostUsd());
    }

    @Test
    @DisplayName("AO-R2: a VALID cached usage settles below the reservation, as the provider reported it")
    void validDiscountRefunds() throws Exception {
        Tenant t = tenant("r2-valid-cache");
        stubMessagesSync(t.marker(), CACHED, "{\"input_tokens\":2,\"output_tokens\":5,\"cache_read_input_tokens\":40}");
        assertThat(chat(CACHED, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("OBSERVED");
        // 2 x 1.0 + 40 x 0.1 + 5 x 2.0, per 1000
        assertThat(b.row().getCostUsd()).isEqualByComparingTo("0.016000");
        assertThat(b.settledMicros()).isEqualTo(16_000L).isLessThan(b.reservedMicros());
        assertThat(b.dispatchCost()).isEqualByComparingTo(b.row().getCostUsd());
    }

    @Test
    @DisplayName("AO-R2: a VALID overrun settles above the reservation, never clamped")
    void validOverrunKept() throws Exception {
        Tenant t = tenant("r2-overrun");
        stubChatSync(t.marker(), GPT, "{\"prompt_tokens\":3000,\"completion_tokens\":100,\"total_tokens\":3100}");
        assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("OBSERVED");
        assertThat(b.row().getCostUsd()).isEqualByComparingTo("3.200000");
        assertThat(b.settledMicros()).isEqualTo(3_200_000L).isGreaterThan(b.reservedMicros());
    }

    // ── AO-R3: a multiline event is audited like a single-line one ────────────────────────────────────────────

    @Test
    @DisplayName("AO-R3: a usage contradiction split across two data lines of one event is ESTIMATED and floored")
    void multilineContradiction() throws Exception {
        Tenant t = tenant("r3-multi");
        stubRawStream(t.marker(), contentChunk(GPT) + finishChunk(GPT) + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"" + GPT + "\",\"choices\":[],\"usage\":\ndata: " + REASONING + "}\n\n" + "data: [DONE]\n\n", 0);
        ResponseEntity<String> r = chat(GPT, t.marker(), true);
        assertThat(r.getBody()).contains("Answer: 7").contains("[DONE]");
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).as("the assembled event is audited").isEqualTo("ESTIMATED");
        assertThat(b.row().getCompletionTokens()).isEqualTo(Math.max(21, MAX_TOKENS));
    }

    @Test
    @DisplayName("AO-R3: the valid multiline twin stays OBSERVED and exact")
    void multilineValidTwin() throws Exception {
        Tenant t = tenant("r3-multi-valid");
        stubRawStream(t.marker(), contentChunk(GPT) + finishChunk(GPT) + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"" + GPT + "\",\"choices\":[],\"usage\":\ndata: " + VALID + "}\n\n" + "data: [DONE]\n\n", 0);
        assertThat(chat(GPT, t.marker(), true).getBody()).contains("[DONE]");
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("OBSERVED");
        assertThat(b.row().getPromptTokens()).isEqualTo(40);
        assertThat(b.row().getCompletionTokens()).isEqualTo(8);
    }

    // ── PF-AO-1: the provider's claimed identity is evidence, not a tariff ────────────────────────────────────

    @Test
    @DisplayName("PF-AO-1 sync: an unknown served name is unverified at the dispatched tariff")
    void unknownServedNameSync() throws Exception {
        Tenant t = tenant("p1-unknown");
        stubChatSync(t.marker(), "gpt-unknown-2099", VALID);
        ResponseEntity<String> r = chat(GPT, t.marker(), false);
        assertThat(r.getStatusCode().value()).as("the answer is delivered").isEqualTo(200);
        assertThat(JSON.readTree(r.getBody()).at("/choices/0/message/content").asText()).isEqualTo("Answer: 7");
        // F-3: the reported name is disclosed on the header only - never in the body, not even in the usage marker
        assertThat(r.getHeaders().getFirst("X-Provider-Model")).isEqualTo("gpt-unknown-2099");
        assertThat(r.getBody()).doesNotContain("gpt-unknown-2099");
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("ESTIMATED");
        assertThat(b.row().getModel()).as("the dispatched deployment").isEqualTo(GPT);
        assertThat(b.settledMicros()).isGreaterThanOrEqualTo(b.reservedMicros());
        assertThat(b.row().getCostUsd()).as("priced at the dispatched tariff")
                .isEqualByComparingTo(max(price(b.row().getPromptTokens(), b.row().getCompletionTokens(), 1, 2), micros(b.reservedMicros())));
    }

    @Test
    @DisplayName("PF-AO-1 sync: a known DEARER served name never selects its own tariff")
    void dearerServedNameSync() throws Exception {
        Tenant t = tenant("p1-dearer");
        stubMessagesSync(t.marker(), EXPENSIVE, "{\"input_tokens\":40,\"output_tokens\":8}");
        assertThat(chat(HAIKU, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("ESTIMATED");
        assertThat(b.row().getModel()).isEqualTo(HAIKU);
        assertThat(b.row().getCostUsd()).as("the requested deployment's tariff, never the claimed one")
                .isEqualByComparingTo(max(price(b.row().getPromptTokens(), b.row().getCompletionTokens(), 1, 2), micros(b.reservedMicros())));
    }

    @Test
    @DisplayName("PF-AO-1 sync: a response that names no model at all is unverified")
    void absentIdentitySync() throws Exception {
        Tenant t = tenant("p1-absent");
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(t.marker()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1700000000,"
                                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Answer: 7\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":" + VALID + "}")));
        assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        assertThat(booking(t).row().getUsageProvenance()).isEqualTo("ESTIMATED");
    }

    @Test
    @DisplayName("PF-AO-1 SSE: a stream naming another model is unverified")
    void mismatchedStream() throws Exception {
        Tenant t = tenant("p1-sse");
        stubChatStream(t.marker(), "gpt-unknown-2099", VALID);
        assertThat(chat(GPT, t.marker(), true).getBody()).contains("Answer: 7")
                .as("F-3: no reported name in the client's stream").doesNotContain("gpt-unknown-2099");
        assertThat(booking(t).row().getUsageProvenance()).isEqualTo("ESTIMATED");
    }

    @Test
    @DisplayName("PF-AO-1 SSE: identities that conflict within one stream are unverified")
    void conflictingStream() throws Exception {
        Tenant t = tenant("p1-conflict");
        stubRawStream(t.marker(), contentChunk(GPT) + finishChunk(GPT)
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-other\","
                + "\"choices\":[],\"usage\":" + VALID + "}\n\n" + "data: [DONE]\n\n", 0);
        assertThat(chat(GPT, t.marker(), true).getBody()).contains("Answer: 7")
                .as("F-3: no reported name in the client's stream").doesNotContain("gpt-other");
        assertThat(booking(t).row().getUsageProvenance()).isEqualTo("ESTIMATED");
    }

    @Test
    void lateUsageFreeIdentityConflictTaintsPreviouslyEmittedUsage() throws Exception {
        lateStreamVerdict("gpt-late-conflict", false);
    }

    @Test
    void lateUnauditedEventTaintsPreviouslyEmittedUsage() throws Exception {
        lateStreamVerdict(GPT, true);
    }

    @Test
    void pacedStreamWithConsistentIdentityKeepsObservedUsage() throws Exception {
        lateStreamVerdict(GPT, false);
    }

    private void lateStreamVerdict(String lateModel, boolean unaudited) throws Exception {
        QualityCostSelector sampler = withSampler();
        try {
            String scope = costScope(true, "late-trust");
            Tenant t = tenant("late-trust");
            String first = contentChunk(GPT).replace("\"choices\":", "\"usage\":" + VALID + ",\"choices\":");
            StringBuilder sse = new StringBuilder(first);
            // More than the SDK's overlapping two-frame buffer, paced over several socket reads.
            for (int i = 0; i < 8; i++) sse.append(contentChunk(GPT));
            if (unaudited) sse.append("data: not-json\n\n");
            sse.append(contentChunk(lateModel)).append(finishChunk(lateModel)).append("data: [DONE]\n\n");
            provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(t.marker()))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                            .withBody(sse.toString()).withChunkedDribbleDelay(40, 4000)));
            String answer = chat(GPT, t.marker(), true).getBody();
            boolean bad = unaudited || !GPT.equals(lateModel);
            assertThat(answer).contains("Answer: 7");
            if (bad) {
                assertMoneyFloor(t);
                assertThat(only(sampler, scope).pricedUpdates()).isZero();
                if (!unaudited) {
                    var cached = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.api.dto.ChatCompletionResponse.class);
                    org.mockito.Mockito.verify(cacheSpy).store(any(), cached.capture(), anyString(), any(), any(), any(), any());
                    assertThat(cached.getValue().usage().unverified()).startsWith("native_model_conflict");
                    assertThat(cached.getValue().usage().promptTokens()).as("cache/learning sees reported counts, not booking floor").isEqualTo(40);
                    assertThat(dev.pointsman.gateway.tenancy.UsageCosts.costEvidenceProblem(cached.getValue().usage())).isNotNull();
                }
            } else {
                assertThat(booking(t).row().getUsageProvenance()).isEqualTo("OBSERVED");
                assertThat(only(sampler, scope).pricedUpdates()).isEqualTo(1);
            }
            assertNextRequestAdmitted(t);
        } finally {
            restore();
        }
    }

    @Test
    @DisplayName("PF-AO-1 SSE: identity established by the first chunk need not be repeated by the last")
    void identityFromTheFirstChunk() throws Exception {
        Tenant t = tenant("p1-first");
        stubRawStream(t.marker(), contentChunk(GPT) + finishChunk(GPT)
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"choices\":[],\"usage\":" + VALID + "}\n\n" + "data: [DONE]\n\n", 0);
        assertThat(chat(GPT, t.marker(), true).getBody()).contains("[DONE]");
        assertThat(booking(t).row().getUsageProvenance()).isEqualTo("OBSERVED");
    }

    @Test
    @DisplayName("PF-AO-1 + AO-R1: a mismatched answer teaches the cost sampler no cost")
    void mismatchTeachesNoCost() throws Exception {
        QualityCostSelector sampler = withSampler();
        try {
            String scope = costScope(false, "p1-learning");
            Tenant t = tenant("p1-learning");
            stubChatSync(t.marker(), "gpt-unknown-2099", VALID);
            assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
            awaitRows(t.key(), 1);
            assertThat(only(sampler, scope).pricedUpdates()).isZero();
        } finally {
            restore();
        }
    }

    /** New API (V68): an explicitly accepted dated snapshot is a verified identity; the reported id is recorded. */
    @Test
    @DisplayName("PF-AO-1 (V68): an accepted alias is OBSERVED, a mismatch records the reported id on the dispatch")
    void acceptedAliasAndReportedId() throws Exception {
        jdbc.update("update models set accepted_response_models = array['" + GPT + "', '" + GPT + "-2026-10-01'] "
                + "where model_id = ?", GPT);
        modelRegistry.reload();
        try {
            Tenant t = tenant("p1-alias");
            stubChatSync(t.marker(), GPT + "-2026-10-01", VALID);
            assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
            assertThat(booking(t).row().getUsageProvenance()).isEqualTo("OBSERVED");
            Tenant u = tenant("p1-reported");
            stubChatSync(u.marker(), "gpt-unknown-2099", VALID);
            assertThat(chat(GPT, u.marker(), false).getStatusCode().value()).isEqualTo(200);
            assertThat(booking(u).row().getUsageProvenance()).isEqualTo("ESTIMATED");
            assertThat(jdbc.queryForObject("select reported_model from provider_dispatches where api_key_id = ?",
                    String.class, u.key())).isEqualTo("gpt-unknown-2099");
        } finally {
            jdbc.update("update models set accepted_response_models = '{}' where model_id = ?", GPT);
            modelRegistry.reload();
        }
    }

    // ── PF-AO-2: the terminal outcome of a committed stream ────────────────────────────────────────────────────

    @Test
    @DisplayName("PF-AO-2: a provider failure after the first chunk keeps HTTP 200 and records the provider error")
    void providerFailureAfterPrefix() throws Exception {
        Tenant t = tenant("p2-error");
        stubRawStream(t.marker(), contentChunk(GPT) + secondChunk(GPT) + padding() + "data: {broken\n\n", 2000);
        ResponseEntity<String> r = chat(GPT, t.marker(), true);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).contains("Answer: 7").contains("\"error\"").doesNotContain("[DONE]");
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getStatus()).as("the status actually sent").isEqualTo(200);
        assertThat(row.getErrorType()).as("the terminal provider failure is recorded").isNotNull()
                .isNotEqualTo("client_cancelled");
        assertThat(dispatchErrorClass(t.key())).as("the physical attempt agrees").isNotNull();
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("PF-AO-2: an upstream that ends without a finish after the first chunk records the truncation")
    void truncatedAfterPrefix() throws Exception {
        Tenant t = tenant("p2-truncated");
        stubRawStream(t.marker(), contentChunk(GPT) + secondChunk(GPT) + padding(), 1500);
        ResponseEntity<String> r = chat(GPT, t.marker(), true);
        assertThat(r.getBody()).contains("Answer: 7").doesNotContain("[DONE]");
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getStatus()).isEqualTo(200);
        assertThat(row.getErrorType()).isEqualTo("upstream_stream_truncated");
        assertThat(dispatchErrorClass(t.key())).isNotNull();
    }

    @Test
    @DisplayName("PF-AO-2: a client leaving after a streamed prefix is recorded as a cancellation, once, slot freed")
    void clientCancelAfterPrefix() throws Exception {
        Tenant t = tenant("p2-cancel");
        stubRawStream(t.marker(), contentChunk(GPT) + secondChunk(GPT) + padding() + padding() + padding()
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + GPT
                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" + "data: [DONE]\n\n", 6000);
        HttpResponse<InputStream> resp = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(body(GPT, t.marker(), true))).build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            byte[] buf = new byte[4096];
            StringBuilder seen = new StringBuilder();
            long end = System.currentTimeMillis() + 8_000;
            while (!seen.toString().contains("Answer: 7") && System.currentTimeMillis() < end) {
                int n = in.read(buf);
                if (n < 0) break;
                seen.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
            assertThat(seen.toString()).as("the prefix was streamed before the client left").contains("Answer: 7");
        }
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getStatus()).isEqualTo(200);
        assertThat(row.getErrorType()).isEqualTo("client_cancelled");
        assertThat(dispatchErrorClass(t.key())).isEqualTo("CANCEL");
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("PF-AO-2: a client leaving after dispatch and before headers is seen at the server's first write; settled once, marked, slot freed")
    void clientCancelBeforeHeaders() throws Exception {
        Tenant t = tenant("p2-cancel-early");
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(t.marker()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withFixedDelay(4000).withBody(streamBody(GPT, VALID))));
        HttpClient client = HttpClient.newHttpClient();
        var future = client.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(body(GPT, t.marker(), true))).build(), HttpResponse.BodyHandlers.ofInputStream());
        Thread.sleep(1_000);   // the send has left; nothing has come back
        future.cancel(true);
        client.shutdownNow();
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getUsageProvenance()).isNotEqualTo("OBSERVED");
        assertThat(row.getErrorType()).as("the cancellation (or the unknown-usage settlement) is recorded")
                .isIn("client_cancelled", "settlement_unavailable");
        assertThat(dispatchErrorClass(t.key())).as("F-4: the physical attempt records the cancellation").isEqualTo("CANCEL");
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("PF-AO-2 / F-4: a client gone before headers, a paced stream whose first chunk is role-only: the dispatch records CANCEL")
    void clientCancelBeforeHeadersAfterARoleOnlyChunk() throws Exception {
        cancelRoleOnly(GPT);
    }

    @Test
    void roleOnlyCancellationPreservesCanonicalAndAcceptedSnapshotIds() throws Exception {
        String alias = GPT + "-2026-10-01";
        jdbc.update("update models set accepted_response_models = ?::text[] where model_id = ?", "{" + alias + "}", GPT);
        modelRegistry.reload();
        try {
            cancelRoleOnly(alias);
        } finally {
            jdbc.update("update models set accepted_response_models = '{}' where model_id = ?", GPT);
            modelRegistry.reload();
        }
    }

    @Test
    void roleOnlyCancellationPreservesCanonicalAndMismatchedIds() throws Exception {
        cancelRoleOnly("unexpected-deployment");
    }

    private void cancelRoleOnly(String reported) throws Exception {
        // the wire shape that exposed F-4 (gc-m1-luna-po-early): the provider holds its headers, then sends a role-only
        // chunk and paces the answer; the gateway relays the role chunk, learns the caller left, and has assembled no
        // content and no usage - the serving dispatch must still record how the stream ended
        Tenant t = tenant("p2-cancel-role");
        StringBuilder sse = new StringBuilder("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\""
                + reported + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n");
        for (String piece : List.of("Work", "ing ", "thro", "ugh ", "it. ", "Answ", "er: ", "7")) {
            sse.append("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"").append(reported)
                    .append("\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"").append(piece).append("\"},\"finish_reason\":null}]}\n\n");
        }
        sse.append(finishChunk(reported)).append("data: [DONE]\n\n");
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(t.marker()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withFixedDelay(3000).withBody(sse.toString()).withChunkedDribbleDelay(44, 11_000)));
        HttpClient client = HttpClient.newHttpClient();
        var future = client.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(body(GPT, t.marker(), true))).build(), HttpResponse.BodyHandlers.ofInputStream());
        Thread.sleep(1_000);   // the send has left; the provider holds its headers
        future.cancel(true);
        client.shutdownNow();
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getUsageProvenance()).isNotEqualTo("OBSERVED");
        assertThat(row.getErrorType()).isIn("client_cancelled", "settlement_unavailable");
        assertThat(dispatchErrorClass(t.key())).as("the serving dispatch records the cancellation, never an UNKNOWN without a class")
                .isEqualTo("CANCEL");
        Map<String, Object> dispatch = jdbc.queryForMap("select model, reported_model, request_id, outcome, usage_provenance, "
                + "prompt_tokens, completion_tokens, cost_usd from provider_dispatches where api_key_id = ?", t.key());
        assertThat(dispatch.get("model")).as("canonical deployment is preserved").isEqualTo(GPT);
        assertThat(dispatch.get("reported_model")).as("the native name has its own column").isEqualTo(reported);
        assertThat(dispatch.get("request_id").toString()).isEqualTo(row.getRequestId().toString());
        assertThat(dispatch.get("outcome")).isEqualTo("UNKNOWN");
        assertThat(dispatch.get("usage_provenance")).isEqualTo("UNKNOWN");
        assertThat(dispatch.get("prompt_tokens")).isNull();
        assertThat(dispatch.get("completion_tokens")).isNull();
        assertThat(dispatch.get("cost_usd")).isNull();
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("PF-AO-2: a completed stream records no terminal error")
    void successfulStreamHasNoTerminalError() throws Exception {
        Tenant t = tenant("p2-success");
        stubChatStream(t.marker(), GPT, VALID);
        assertThat(chat(GPT, t.marker(), true).getBody()).contains("[DONE]");
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getStatus()).isEqualTo(200);
        assertThat(row.getErrorType()).isNull();
        assertThat(dispatchErrorClass(t.key())).isNull();
    }

    // ── assertions and helpers ──────────────────────────────────────────────────────────────────────────────

    record Booking(UsageEvent row, BigDecimal dispatchCost, long reservedMicros, long settledMicros) { }

    private Booking booking(Tenant t) throws Exception {
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        Map<String, Object> d = onlyDispatch(t.key());
        Map<String, Object> res = onlyReservation(t.ruleId());
        return new Booking(row, (BigDecimal) d.get("cost_usd"), ((Number) res.get("reserved_micros")).longValue(),
                ((Number) res.get("settled_micros")).longValue());
    }

    /** The untrusted booking: ESTIMATED; settled MONEY >= reserved money; ledger, dispatch and manifest agree. */
    private void assertMoneyFloor(Tenant t) throws Exception {
        Booking b = booking(t);
        assertThat(b.row().getUsageProvenance()).isEqualTo("ESTIMATED");
        assertThat(b.settledMicros()).as("an untrusted usage never settles below the attempt's reserved money")
                .isGreaterThanOrEqualTo(b.reservedMicros());
        assertThat(b.row().getCostUsd().movePointRight(6).longValueExact()).as("the ledger books what the counter settled")
                .isEqualTo(b.settledMicros());
        assertThat(b.dispatchCost()).as("the physical attempt books the same money").isEqualByComparingTo(b.row().getCostUsd());
    }

    private QualityCostSelector withSampler() {
        QualityCostSelector fresh = new QualityCostSelector(null,
                () -> java.util.random.RandomGeneratorFactory.<java.util.random.RandomGenerator>of("L64X128MixRandom").create(7L));
        controller.setQualityCostSelector(fresh);
        return fresh;
    }

    private void restore() {
        controller.setQualityCostSelector(costSampler);
        reset(routerSpy);
    }

    /** The routing capture of the next request carries an objective: cost scope whose only member is the GPT arm. */
    private String costScope(boolean stream, String name) {
        String scope = "group|" + name + "|" + UUID.randomUUID();
        var arm = RouteCandidate.of("openai", GPT);
        var constraint = new CostObjectiveScope(scope, List.of(arm));
        if (stream) {
            doAnswer(inv -> {
                Object r = inv.callRealMethod();
                ((RoutingOutcome.Capture) inv.getArgument(2)).routeConstraint(constraint);
                return r;
            }).when(routerSpy).stream(any(), any(), any(), any(), any(), any());
        } else {
            doAnswer(inv -> {
                Object r = inv.callRealMethod();
                ((RoutingOutcome.Capture) inv.getArgument(2)).routeConstraint(constraint);
                return r;
            }).when(routerSpy).complete(any(), any(), any(), any(), any(), any());
        }
        return scope;
    }

    private static QualityCostSelector.ArmView only(QualityCostSelector sampler, String scope) {
        List<QualityCostSelector.ArmView> arms = sampler.arms(scope);
        assertThat(arms).as("the serving arm was observed").hasSize(1);
        return arms.get(0);
    }

    private void assertNextRequestAdmitted(Tenant t) throws Exception {
        String marker = t.marker() + "-next";
        stubChatSync(marker, GPT, VALID);
        assertThat(chat(GPT, marker, false).getStatusCode().value()).as("the slot came back").isEqualTo(200);
    }

    private static BigDecimal price(int prompt, int completion, int in, int out) {
        return BigDecimal.valueOf((long) prompt * in + (long) completion * out).divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
    }

    private static BigDecimal micros(long m) {
        return BigDecimal.valueOf(m).movePointLeft(6);
    }

    private static BigDecimal max(BigDecimal a, BigDecimal b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    record Tenant(UUID key, UUID ruleId, String marker) { }

    private Tenant tenant(String name) {
        UUID key = UUID.randomUUID();
        UUID orgId = identityAdmin.createOrganization("tc-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, orgId, null, null, new IdentityBundle.Limits(1), IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        UUID ruleId = UUID.nameUUIDFromBytes(("tc-key-cost-" + key).getBytes(StandardCharsets.UTF_8));
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                ruleId, dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, key.toString()),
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
        return new Tenant(key, ruleId, "tc-" + name + "-" + key);
    }

    private static String token() {
        return dev.pointsman.gateway.identity.TestTokens.token("tc-key");
    }

    private static String body(String model, String content, boolean stream) {
        return "{\"model\":\"" + model + "\",\"max_tokens\":" + MAX_TOKENS + ",\"stream\":" + stream
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}";
    }

    private ResponseEntity<String> chat(String model, String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token());
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(body(model, content, stream), headers), String.class);
    }

    private void stubChatSync(String marker, String echoedModel, String usage) {
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1700000000,\"model\":\"" + echoedModel + "\","
                                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Answer: 7\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":" + usage + "}")));
    }

    private static String finishChunk(String echoedModel) {
        return "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + echoedModel
                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
    }

    /** A second content chunk: the SDK releases a streamed chunk when the next event arrives, so a prefix that must
     *  reach the client before a later failure or cancellation is followed by one more event first (T-2). */
    private static String secondChunk(String echoedModel) {
        return "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + echoedModel
                + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" (working)\"},\"finish_reason\":null}]}\n\n";
    }

    private static String contentChunk(String echoedModel) {
        return "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + echoedModel
                + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Answer: 7\"},\"finish_reason\":null}]}\n\n";
    }

    /** An SSE comment: ignored by every reader, it spaces the events of a dribbled body out in time. */
    private static String padding() {
        return ": " + " ".repeat(400) + "\n\n";
    }

    private static String streamBody(String echoedModel, String usage) {
        return contentChunk(echoedModel)
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + echoedModel
                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + echoedModel
                + "\",\"choices\":[],\"usage\":" + usage + "}\n\n"
                + "data: [DONE]\n\n";
    }

    private void stubChatStream(String marker, String echoedModel, String usage) {
        stubRawStream(marker, streamBody(echoedModel, usage), 0);
    }

    private void stubRawStream(String marker, String sse, int dribbleMs) {
        var response = aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(sse);
        if (dribbleMs > 0) {
            response = response.withChunkedDribbleDelay(40, dribbleMs);
        }
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker)).willReturn(response));
    }

    private void stubMessagesSync(String marker, String echoedModel, String usage) {
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + echoedModel + "\","
                                + "\"content\":[{\"type\":\"text\",\"text\":\"Answer: 7\"}],\"stop_reason\":\"end_turn\","
                                + "\"stop_sequence\":null,\"usage\":" + usage + "}")));
    }

    private void stubMessagesStream(String marker, String echoedModel, String startUsage, String deltaUsage) {
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(
                        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                                + "\"role\":\"assistant\",\"model\":\"" + echoedModel + "\",\"content\":[],\"stop_reason\":null,"
                                + "\"stop_sequence\":null,\"usage\":" + startUsage + "}}\n\n"
                                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,"
                                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                                + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Answer: 7\"}}\n\n"
                                + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                                + "\"stop_sequence\":null},\"usage\":" + deltaUsage + "}\n\n"
                                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")));
    }

    private List<UsageEvent> awaitRows(UUID key, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline
                && usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).count() < atLeast) {
            Thread.sleep(100);
        }
        Thread.sleep(1_000);   // a late second row would show here
        return usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
    }

    private static UsageEvent onlyRow(List<UsageEvent> rows) {
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private Map<String, Object> onlyDispatch(UUID key) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select outcome, usage_provenance, prompt_tokens, completion_tokens, cost_usd, error_class "
                    + "from provider_dispatches where api_key_id = ?", key);
            if (!rows.isEmpty() && rows.stream().noneMatch(r -> "UNKNOWN".equals(r.get("outcome")))) break;
            Thread.sleep(100);
        }
        assertThat(rows).as("exactly one physical send").hasSize(1);
        return rows.get(0);
    }

    private String dispatchErrorClass(UUID key) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select outcome, error_class from provider_dispatches where api_key_id = ?", key);
            if (!rows.isEmpty() && rows.stream().noneMatch(r -> "UNKNOWN".equals(r.get("outcome")) && r.get("error_class") == null)) break;
            Thread.sleep(100);
        }
        assertThat(rows).as("exactly one physical send").hasSize(1);
        return (String) rows.get(0).get("error_class");
    }

    private Map<String, Object> onlyReservation(UUID ruleId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select state, reserved_micros, settled_micros from counter_reservation where rule_id = ?", ruleId);
            if (!rows.isEmpty() && rows.stream().allMatch(r -> r.get("settled_micros") != null)) break;
            Thread.sleep(100);
        }
        assertThat(rows).as("one reservation for the one request").hasSize(1);
        assertThat(rows.get(0).get("state")).isEqualTo("SETTLED");
        return rows.get(0);
    }
}
