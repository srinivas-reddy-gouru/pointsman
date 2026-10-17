package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import dev.pointsman.gateway.tenancy.JournalBarriers;
import dev.pointsman.gateway.tenancy.JournalSaturation;
import dev.pointsman.gateway.tenancy.RequestIdentity;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Follow-up 3 (Codex ruling on e5bf16e1): after a TYPED journal-admission refusal of a request with no provider
 * obligation, the optional failure-ledger row is skipped - it would be a new journal identity, and when a place frees it
 * is admitted and then waits for a stalled filesystem permit, holding the refusal (sync) or the stream's settlement.
 *
 * <p>The barrier makes that wait deterministic instead of a timing assertion: the journal is saturated with every
 * filesystem permit stalled and all but one admission place queued; the last place is held bare and is FREED at the
 * request's first refusal, synchronously, before the refused caller can ask again. From then on, a further journal
 * attempt would be admitted and block until storage recovers. Each case then asserts, while storage is STILL stalled,
 * that the client's outcome arrived and the required cleanup finished (reservations RELEASED, concurrency slot free,
 * stream settlement done), that no failure-row attempt was made, and afterwards that no usage row, dispatch or provider
 * call exists for it. Bounded waits (tens of seconds) against explicit events; no wall-clock threshold is asserted.
 * Positive control: an ordinary journal I/O failure (not an admission refusal) still attempts its failure row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@dev.pointsman.gateway.cache.WithSemanticCache
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class JournalRefusalFailureRowTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String MODEL = "gpt-e2e-a";
    static final long HOLD_MS = 2_000;
    /** How long the stalled-storage phase may take for an outcome that does NOT wait on the journal. Generous: a
     *  regression holds the request until the saturation barrier's own 60 s limit, so it fails this bound. */
    static final long BOUND_S = 30;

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
        var journal = java.nio.file.Files.createTempDirectory("pointsman-refusal-row-journal-");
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
        registry.add("pointsman.pricing.models." + MODEL + ".input-per-1k", () -> "1.0");
        registry.add("pointsman.pricing.models." + MODEL + ".output-per-1k", () -> "1.0");
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
        registry.add("pointsman.cache.single-flight.follower-timeout-ms", () -> "60000");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired UsageEventRepository usageEvents;
    @Autowired JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.tenancy.UsageJournal journal;
    @Autowired dev.pointsman.gateway.streaming.StreamSettlementExecutor settlements;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    @MockitoBean IdentityResolver identityResolver;
    @MockitoSpyBean dev.pointsman.gateway.tenancy.UsageRecorder recorder;
    @MockitoSpyBean dev.pointsman.gateway.cache.SingleFlight singleFlight;
    @MockitoSpyBean dev.pointsman.gateway.guardrail.GuardrailService guardrails;

    @AfterEach
    void clearGate() {
        JournalBarriers.clear(journal);
    }

    record Tenant(UUID key, UUID ruleId) { }

    // ------------------------------------------------------------------------------------------------ direct refusals

    @Test
    void aSyncRefusalAndItsCleanupFinishWhileStorageIsStillStalled() throws Exception {
        Tenant t = tenant("sync");
        String marker = "refusal-row-sync-" + t.key();
        stubSync(marker, 0);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var saturated = JournalSaturation.saturateHoldingOnePlace(journal)) {
            AtomicInteger refusals = JournalBarriers.freeHeldPlaceAtFirstRefusal(journal, saturated);
            ResponseEntity<String> r = withinBound(pool.submit(() -> chat(marker, false)), "the synchronous refusal");
            assertThat(refusals.get()).as("the barrier fired: a place was freed after the refusal").isPositive();
            UUID id = refusedCleanly(r);
            assertCleanupDone(t, id);
            assertNoFailureRowAttempt(id);
        }
        assertNothingRecordedOrSent(t, marker);
    }

    @Test
    void aLiveStreamRefusalsSettlementFinishesWhileStorageIsStillStalled() throws Exception {
        Tenant t = tenant("stream");
        String marker = "refusal-row-stream-" + t.key();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("data: [DONE]\n\n")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var saturated = JournalSaturation.saturateHoldingOnePlace(journal)) {
            AtomicInteger refusals = JournalBarriers.freeHeldPlaceAtFirstRefusal(journal, saturated);
            ResponseEntity<String> r = withinBound(pool.submit(() -> chat(marker, true)), "the stream's refusal");
            assertThat(refusals.get()).isPositive();
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getBody()).contains("accounting_unavailable");
            UUID id = UUID.fromString(r.getHeaders().getFirst(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
            // the stream's settlement - where its failure row used to be written - completes with storage still stalled
            assertThat(eventually(() -> settlements.outstanding(), 0L))
                    .as("the refused stream's settlement finished without waiting on the journal").isZero();
            assertCleanupDone(t, id);
            assertNoFailureRowAttempt(id);
        }
        assertNothingRecordedOrSent(t, marker);
    }

    @Test
    void aRefusedCacheHitAndItsCleanupFinishWhileStorageIsStillStalled() throws Exception {
        Tenant t = tenant("hit");
        String marker = "refusal-row-hit-" + t.key();
        stubSync(marker, 0);
        ResponseEntity<String> first = chat(marker, false);   // healthy: stores the answer (exact tier)
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        UUID firstId = UUID.fromString(first.getHeaders().getFirst(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
        awaitRows(t.key(), 1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var saturated = JournalSaturation.saturateHoldingOnePlace(journal)) {
            AtomicInteger refusals = JournalBarriers.freeHeldPlaceAtFirstRefusal(journal, saturated);
            ResponseEntity<String> r = withinBound(pool.submit(() -> chat(marker, false)), "the refused cache hit");
            assertThat(refusals.get()).isPositive();
            UUID id = refusedCleanly(r);
            assertThat(r.getHeaders().getFirst("X-Cache")).as("a refused hit is not announced").isNull();
            assertCleanupDone(t, id);
            assertNoFailureRowAttempt(id);
        }
        provider.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker)));
        assertThat(awaitRows(t.key(), 1)).as("only the first request's row").extracting(UsageEvent::getRequestId)
                .containsExactly(firstId);
    }

    // ----------------------------------------------------------------------------------------------- coalesced exits

    @Test
    void aCoalescedFollowerRefusedAtItsDeliveryDoesNotRetryTheJournal() throws Exception {
        coalesced("follower", false);
    }

    @Test
    void aBlockedFollowerKeepsIts400AndDoesNotAskTheJournalAgain() throws Exception {
        coalesced("blocked", true);
    }

    private void coalesced(String name, boolean followerBlocked) throws Exception {
        Tenant t = tenant(name);
        String marker = "refusal-row-" + name + "-" + t.key();
        stubSync(marker, HOLD_MS);
        var calls = new AtomicInteger();
        var followerAtOutput = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {   // the follower's own output stage, after the leader published
                followerAtOutput.countDown();
                if (!proceed.await(90, TimeUnit.SECONDS)) throw new AssertionError("the test never released the follower");
                if (followerBlocked) throw new dev.pointsman.gateway.guardrail.GuardrailViolationException("test-output", "blocked");
            }
            return inv.callRealMethod();
        }).when(guardrails).applyOutput(any(), any(), anyString(), any(), any(), any());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResponseEntity<String>> leader = pool.submit(() -> chat(marker, false));
            awaitProviderCall(marker);
            Future<ResponseEntity<String>> follower = pool.submit(() -> chat(marker, false));
            verify(singleFlight, timeout(5_000).times(2)).share(anyString(), any());
            assertThat(followerAtOutput.await(HOLD_MS + 20_000, TimeUnit.MILLISECONDS)).isTrue();
            ResponseEntity<String> f;
            try (var saturated = JournalSaturation.saturateHoldingOnePlace(journal)) {
                AtomicInteger refusals = JournalBarriers.freeHeldPlaceAtFirstRefusal(journal, saturated);
                proceed.countDown();   // the follower settles now
                f = withinBound(follower, followerBlocked ? "the blocked follower's 400" : "the refused follower");
                assertThat(refusals.get()).isPositive();
                UUID id = UUID.fromString(f.getHeaders().getFirst(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
                if (followerBlocked) {
                    assertThat(f.getStatusCode().value()).as("the caller keeps its own outcome").isEqualTo(400);
                } else {
                    assertThat(f.getStatusCode().value()).isEqualTo(503);
                    assertThat(f.getBody()).contains("accounting_unavailable");
                }
                var res = reservationsOf(t.ruleId(), id);
                assertThat(res).as("the follower's reservation is released while storage is stalled").hasSize(1);
                assertThat(res.get(0).get("state")).isEqualTo("RELEASED");
                assertNoFailureRowAttempt(id);
            }
            ResponseEntity<String> l = leader.get(60, TimeUnit.SECONDS);
            assertThat(l.getStatusCode().value()).as("the leader's own accounting is untouched").isEqualTo(200);
        }
        List<UsageEvent> rows = awaitRows(t.key(), 1);
        assertThat(rows).as("one row: the leader's; no follower row").hasSize(1);
        assertThat(rows.get(0).getOrigin()).isEqualTo("UPSTREAM");
        assertThat(rows.get(0).getCostUsd()).isEqualByComparingTo("0.10");
        provider.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker)));
        assertThat(eventually(() -> concurrencyHeld(t.key()), 0L)).isZero();
    }

    // ------------------------------------------------------------------------------------------------ positive control

    @Test
    void aRealJournalIoFailureStillAttemptsItsFailureRow() throws Exception {
        Tenant t = tenant("io");
        String marker = "refusal-row-io-" + t.key();
        stubSync(marker, 0);
        AtomicInteger failed = JournalBarriers.failNextFlushes(journal, 1);   // NOT an admission refusal
        ResponseEntity<String> r = chat(marker, false);
        assertThat(failed.get()).isEqualTo(1);
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        UUID id = UUID.fromString(r.getHeaders().getFirst(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
        ArgumentCaptor<RequestIdentity> ids = ArgumentCaptor.forClass(RequestIdentity.class);
        verify(recorder, atLeast(1)).recordFailure(any(), any(), any(), anyInt(), any(), any(), any(), ids.capture());
        assertThat(ids.getAllValues()).as("an ordinary I/O failure keeps its failure-row attempt")
                .anyMatch(i -> id.equals(i.requestId()));
    }

    // ------------------------------------------------------------------------------------------------------- helpers

    private static <T> T withinBound(Future<T> f, String what) throws Exception {
        try {
            return f.get(BOUND_S, TimeUnit.SECONDS);
        } catch (TimeoutException held) {
            return fail(what + " did not finish while storage was stalled: it waited on the journal");
        }
    }

    private static UUID refusedCleanly(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).contains("accounting_unavailable");
        return UUID.fromString(r.getHeaders().getFirst(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
    }

    /** Required cleanup, checked while storage is still stalled: every reservation RELEASED, the slot free. */
    private void assertCleanupDone(Tenant t, UUID id) throws InterruptedException {
        var res = reservationsOf(t.ruleId(), id);
        assertThat(res).as("the refused request's reservation rows").hasSize(1);
        assertThat(res).allMatch(r -> "RELEASED".equals(r.get("state")));
        assertThat(eventually(() -> concurrencyHeld(t.key()), 0L)).as("the concurrency slot is released").isZero();
    }

    private void assertNoFailureRowAttempt(UUID id) {
        ArgumentCaptor<RequestIdentity> ids = ArgumentCaptor.forClass(RequestIdentity.class);
        verify(recorder, atLeast(0)).recordFailure(any(), any(), any(), anyInt(), any(), any(), any(), ids.capture());
        assertThat(ids.getAllValues()).as("no optional failure-row attempt after a clean journal refusal")
                .noneMatch(i -> i != null && id.equals(i.requestId()));
    }

    private void assertNothingRecordedOrSent(Tenant t, String marker) throws InterruptedException {
        assertThat(awaitRows(t.key(), 0)).as("a clean journal refusal has no usage row").isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from provider_dispatches where api_key_id = ?", Long.class, t.key()))
                .as("no dispatch").isZero();
        provider.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker)));
    }

    private Tenant tenant(String name) {
        UUID key = UUID.randomUUID();
        UUID orgId = identityAdmin.createOrganization("refusal-row-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, orgId, null, null, new IdentityBundle.Limits(5), IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        UUID ruleId = UUID.nameUUIDFromBytes(("refusal-row-key-cost-" + key).getBytes());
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
        return new Tenant(key, ruleId);
    }

    private void stubSync(String marker, long delayMs) {
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withFixedDelay((int) delayMs).withBody("""
                        {"id":"c1","object":"chat.completion","created":1700000000,"model":"%s",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""".formatted(MODEL))));
    }

    private ResponseEntity<String> chat(String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("refusal-row-key"));
        String body = "{\"model\":\"" + MODEL + "\",\"temperature\":0,\"max_tokens\":100,\"stream\":" + stream
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    private void awaitProviderCall(String marker) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))).isEmpty()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("the leader never reached the provider");
            Thread.sleep(20);
        }
    }

    private List<UsageEvent> awaitRows(UUID key, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline
                && usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).count() < atLeast) {
            Thread.sleep(100);
        }
        Thread.sleep(1_000);   // a late row would show here
        return usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
    }

    /** One request's manifest rows for the rule, waited on (bounded) until none is ADMITTED. */
    private List<Map<String, Object>> reservationsOf(UUID ruleId, UUID requestId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select request_id, state from counter_reservation where rule_id = ? and request_id = ?",
                    ruleId, requestId);
            if (!rows.isEmpty() && rows.stream().noneMatch(r -> "ADMITTED".equals(r.get("state")))) break;
            Thread.sleep(100);
        }
        return rows;
    }

    private static long eventually(java.util.function.LongSupplier read, long expected) {
        long deadline = System.currentTimeMillis() + 15_000, v = read.getAsLong();
        while (v != expected && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            v = read.getAsLong();
        }
        return v;
    }

    private long concurrencyHeld(UUID key) {
        var f = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                new org.springframework.data.redis.connection.RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        var t = new org.springframework.data.redis.core.StringRedisTemplate(f);
        t.afterPropertiesSet();
        long held = 0;
        for (String k : t.keys("*conc:key=" + key + "*")) {
            Long n = t.opsForZSet().zCard(k);
            held += n == null ? 0 : n;
        }
        f.destroy();
        return held;
    }
}
