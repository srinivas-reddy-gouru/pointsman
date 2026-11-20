package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.JournalSaturation;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bounded-journal follow-up (Codex review F2): a COALESCED FOLLOWER's settlement is the request's first journal record,
 * so both of its exits must secure the request identity before anything settles - {@code settle()} for an ordinary
 * delivery, {@code settleBilled()} when the follower's own output stage refuses the shared answer. With the journal
 * saturated at that moment the follower is refused and its admission must be RELEASED; the leader's charge stands.
 *
 * <p>This context is the release profile's accounting shape: Postgres with the migrations, a real Redis counter store,
 * the durable journal, the reservation manifest, the reconcile applier and transaction-first settlement. The
 * leader/follower relationship is established, not hoped for: the provider answer is held back, the leader's send is
 * observed at the stub, and the follower is observed entering single-flight while the leader is still in flight. The
 * follower is then parked at its OWN output stage - the second output-guardrail call, which runs only after the leader
 * has published - and only then is journal admission saturated. (Saturating any earlier stalls the LEADER instead: it
 * journals its dispatch settlement before it publishes.) Each exit has a healthy control with the same choreography.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@dev.pointsman.gateway.cache.WithSemanticCache
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CoalescedFollowerJournalRefusalTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String MODEL = "gpt-e2e-a";
    static final long HOLD_MS = 2_000;   // the provider holds its answer until the follower has joined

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
        var journal = java.nio.file.Files.createTempDirectory("pointsman-coalesced-journal-");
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
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    @MockitoBean IdentityResolver identityResolver;
    @MockitoSpyBean dev.pointsman.gateway.cache.SingleFlight singleFlight;
    @MockitoSpyBean dev.pointsman.gateway.guardrail.GuardrailService guardrails;

    /** One scenario's observable result. */
    record Outcome(UUID key, int leaderStatus, int followerStatus, String followerBody, List<UsageEvent> rows,
                   List<Map<String, Object>> reservations, long providerCalls) { }

    // --------------------------------------------------------------------------------------------- ordinary delivery

    @Test
    void healthyControlAFollowerDeliversACoalescedRowAndSettlesNothingOfItsOwn() throws Exception {
        Outcome o = scenario("healthy-settle", false, false);
        assertThat(o.leaderStatus()).isEqualTo(200);
        assertThat(o.followerStatus()).as("the follower shares the leader's answer").isEqualTo(200);
        assertThat(o.providerCalls()).as("one send for two deliveries").isEqualTo(1);
        UsageEvent leader = onlyRow(o, "UPSTREAM");
        UsageEvent follower = onlyRow(o, "COALESCED");
        assertThat(leader.getCostUsd()).isEqualByComparingTo("0.10");
        assertThat(follower.getCostUsd()).as("a follower paid nothing").isEqualByComparingTo("0");
        assertNoAdmittedResidueAndCounterEqualsTheLeader(o);
    }

    @Test
    void aFollowerRefusedAtJournalAdmissionIsA503AndReleasesItsReservation() throws Exception {
        Outcome o = scenario("refused-settle", true, false);
        assertThat(o.leaderStatus()).as("the leader's settlement waits for the journal and completes").isEqualTo(200);
        assertThat(o.followerStatus()).isEqualTo(503);
        assertThat(o.followerBody()).contains("accounting_unavailable");
        assertThat(o.providerCalls()).as("the follower never sends").isEqualTo(1);
        onlyRow(o, "UPSTREAM");
        assertThat(o.rows()).as("no coalesced delivery row for a refused follower").noneMatch(r -> "COALESCED".equals(r.getOrigin()));
        assertNoAdmittedResidueAndCounterEqualsTheLeader(o);
        assertFollowerReleased(o);
    }

    // --------------------------------------------------------------------------------------------- output-policy exit

    @Test
    void healthyControlAFollowerRefusedByItsOutputStageSettlesItsDeliveryAt400() throws Exception {
        Outcome o = scenario("healthy-billed", false, true);
        assertThat(o.leaderStatus()).isEqualTo(200);
        assertThat(o.followerStatus()).as("the follower's own output stage refused the shared answer").isEqualTo(400);
        assertThat(o.providerCalls()).isEqualTo(1);
        onlyRow(o, "UPSTREAM");
        UsageEvent follower = onlyRow(o, "COALESCED");
        assertThat(follower.getStatus()).as("the delivery row carries the client's status").isEqualTo(400);
        assertThat(follower.getCostUsd()).isEqualByComparingTo("0");
        assertNoAdmittedResidueAndCounterEqualsTheLeader(o);
    }

    @Test
    void aFollowerRefusedByItsOutputStageAndThenByTheJournalReleasesItsReservation() throws Exception {
        Outcome o = scenario("refused-billed", true, true);
        assertThat(o.leaderStatus()).isEqualTo(200);
        assertThat(o.followerStatus()).as("the caller sees its own refusal, the output-stage block")
                .isEqualTo(400);
        assertThat(o.providerCalls()).isEqualTo(1);
        onlyRow(o, "UPSTREAM");
        assertThat(o.rows()).noneMatch(r -> "COALESCED".equals(r.getOrigin()));
        assertNoAdmittedResidueAndCounterEqualsTheLeader(o);
        assertFollowerReleased(o);
    }

    // --------------------------------------------------------------------------------------------- the choreography

    private Outcome scenario(String name, boolean saturate, boolean followerOutputBlocked) throws Exception {
        UUID key = UUID.randomUUID();
        // a real tenant: the manifest refuses supra-tenant (root/platform) cost counters and per-attempt MODEL cost
        // rules by design (LimitRuleEngine.unsupportedUnderManifest), so the budget is a key rule at the org's scope -
        // the release workload's shape
        UUID orgId = identityAdmin.createOrganization("coalesced-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle(key, orgId)));
        UUID ruleId = seedKeyBudgetRule(key, orgId);
        String marker = "coalesced-" + name + "-" + key;
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withFixedDelay((int) HOLD_MS)
                        .withBody("""
                                {"id":"c1","object":"chat.completion","created":1700000000,"model":"%s",
                                 "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                                 "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""".formatted(MODEL))));
        // The leader's output stage is the FIRST call and passes. The SECOND call is the follower's, after the leader
        // has published and before the follower settles: it parks there until the test has saturated the journal, then
        // either passes (ordinary delivery -> settle()) or refuses the shared answer (an enforcing output guardrail ->
        // the settleBilled() exit).
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var followerAtOutput = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                followerAtOutput.countDown();
                if (!proceed.await(60, TimeUnit.SECONDS)) throw new AssertionError("the test never released the follower");
                if (followerOutputBlocked) {
                    throw new dev.pointsman.gateway.guardrail.GuardrailViolationException("test-output", "blocked");
                }
            }
            return inv.callRealMethod();
        }).when(guardrails).applyOutput(any(), any(), anyString(), any(), any(), any());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResponseEntity<String>> leader = pool.submit(() -> chat(marker));
            waitForProviderCall(marker);                                        // the leader has sent
            Future<ResponseEntity<String>> follower = pool.submit(() -> chat(marker));
            verify(singleFlight, timeout(5_000).times(2)).share(anyString(), any());   // the follower has joined
            assertThat(followerAtOutput.await(HOLD_MS + 20_000, TimeUnit.MILLISECONDS))
                    .as("the leader published and the follower reached its own output stage").isTrue();
            ResponseEntity<String> followerResponse;
            if (saturate) {
                try (var saturated = JournalSaturation.saturate(journal)) {
                    proceed.countDown();   // the follower settles now, with journal admission full
                    followerResponse = follower.get(30_000, TimeUnit.MILLISECONDS);
                }
            } else {
                proceed.countDown();
                followerResponse = follower.get(30_000, TimeUnit.MILLISECONDS);
            }
            ResponseEntity<String> leaderResponse = leader.get(HOLD_MS + 20_000, TimeUnit.MILLISECONDS);
            List<UsageEvent> rows = awaitRows(key, 1);
            return new Outcome(key, leaderResponse.getStatusCode().value(), followerResponse.getStatusCode().value(),
                    String.valueOf(followerResponse.getBody()), rows, reservations(key, ruleId),
                    provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                            .withRequestBody(containing(marker))).size());
        }
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("coalesced-key"));
        String body = "{\"model\":\"" + MODEL + "\",\"temperature\":0,\"max_tokens\":100,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    private void waitForProviderCall(String marker) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))).isEmpty()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("the leader never reached the provider");
            Thread.sleep(20);
        }
    }

    private static IdentityBundle bundle(UUID key, UUID org) {
        return dev.pointsman.gateway.identity.TestBundles.bundle(key, true, org, null, null,
                new IdentityBundle.Limits(5), IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                List.of());
    }

    private UUID seedKeyBudgetRule(UUID keyId, UUID org) {
        UUID ruleId = UUID.nameUUIDFromBytes(("coalesced-key-cost-" + keyId).getBytes());
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                ruleId, dev.pointsman.gateway.core.store.Derivation.orgScopeId(org),
                Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, keyId.toString()),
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

    private List<UsageEvent> awaitRows(UUID key, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<UsageEvent> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
            if (rows.size() >= atLeast) break;
            Thread.sleep(100);
        }
        Thread.sleep(2_000);   // a late row (a second delivery, a failure row) has time to land
        return usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
    }

    /** Every manifest row of this key's rule, waited on until no ADMITTED row remains or the deadline passes. */
    private List<Map<String, Object>> reservations(UUID key, UUID ruleId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select request_id, state, reserved_micros, settled_micros from counter_reservation"
                    + " where rule_id = ?", ruleId);
            if (rows.stream().noneMatch(r -> "ADMITTED".equals(r.get("state")))) break;
            Thread.sleep(100);
        }
        return rows;
    }

    private static UsageEvent onlyRow(Outcome o, String origin) {
        List<UsageEvent> matching = o.rows().stream().filter(r -> origin.equals(r.getOrigin())).toList();
        assertThat(matching).as("exactly one %s row", origin).hasSize(1);
        return matching.get(0);
    }

    private void assertNoAdmittedResidueAndCounterEqualsTheLeader(Outcome o) {
        assertThat(o.reservations()).as("the key budget rule reserved for both requests").hasSize(2);
        assertThat(o.reservations()).as("no ADMITTED residue").noneMatch(r -> "ADMITTED".equals(r.get("state")));
        assertThat(o.rows().stream().map(UsageEvent::getRequestId).distinct().count())
                .as("no duplicate row for one request").isEqualTo(o.rows().size());
        UUID leaderRequest = onlyRow(o, "UPSTREAM").getRequestId();
        var leaderRes = o.reservations().stream().filter(r -> leaderRequest.equals(r.get("request_id"))).toList();
        assertThat(leaderRes).hasSize(1);
        assertThat(leaderRes.get(0).get("state")).as("the leader's reservation settles").isEqualTo("SETTLED");
        assertThat(((Number) leaderRes.get(0).get("settled_micros")).longValue()).as("at the leader's cost").isEqualTo(100_000L);
        // transaction-first settlement: the applier moves the counter after the settlement commits - poll, bounded
        assertThat(eventually(() -> costCounter(o.key()), 100_000L)).as("the counter holds exactly the leader's charge")
                .isEqualTo(100_000L);
        assertThat(eventually(() -> concurrencyHeld(o.key()), 0L)).as("both concurrency slots are released").isZero();
    }

    private void assertFollowerReleased(Outcome o) {
        UUID leaderRequest = onlyRow(o, "UPSTREAM").getRequestId();
        var followerRes = o.reservations().stream().filter(r -> !leaderRequest.equals(r.get("request_id"))).toList();
        assertThat(followerRes).hasSize(1);
        assertThat(followerRes.get(0).get("state")).as("the refused follower's reservation is RELEASED, not settled")
                .isEqualTo("RELEASED");
        assertThat(o.rows()).as("the follower has no charged row").noneMatch(r -> !leaderRequest.equals(r.getRequestId())
                && r.getCostUsd().signum() != 0);
    }

    private static long eventually(java.util.function.LongSupplier read, long expected) {
        long deadline = System.currentTimeMillis() + 15_000, v = read.getAsLong();
        while (v != expected && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            v = read.getAsLong();
        }
        return v;
    }

    private org.springframework.data.redis.core.StringRedisTemplate redis() {
        var f = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                new org.springframework.data.redis.connection.RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        var t = new org.springframework.data.redis.core.StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }

    private long costCounter(UUID key) {
        var t = redis();
        try {
        long total = 0;
        for (String k : t.keys("*limitrule:" + UUID.nameUUIDFromBytes(("coalesced-key-cost-" + key).getBytes()) + "*")) {
            // the pattern also matches the manifest's hash-typed marker keys; the counters are the string keys
            if (t.type(k) != org.springframework.data.redis.connection.DataType.STRING) continue;
            String v = t.opsForValue().get(k);
            if (v != null) total += Long.parseLong(v.trim());
        }
        return total;
        } finally { ((org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory) t.getConnectionFactory()).destroy(); }
    }

    private long concurrencyHeld(UUID key) {
        var t = redis();
        try {
        long held = 0;
        for (String k : t.keys("*conc:key=" + key + "*")) {
            Long n = t.opsForZSet().zCard(k);
            held += n == null ? 0 : n;
        }
        return held;
        } finally { ((org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory) t.getConnectionFactory()).destroy(); }
    }
}
