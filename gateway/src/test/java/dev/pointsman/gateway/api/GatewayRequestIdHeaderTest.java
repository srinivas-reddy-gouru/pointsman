package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Identity contract of 28 September 2026 (bounded-journal follow-up 2): every {@code /v1} response carries
 * {@code X-Pointsman-Request-ID}, the gateway-minted UUID that keys the request's ledger row, provider dispatches and
 * reservation-manifest rows, so a caller's per-attempt record joins to them even when the request wrote no ledger row.
 * The caller's {@code X-Request-ID} keeps its behaviour and is never an identity; an incoming
 * {@code X-Pointsman-Request-ID} is ignored.
 *
 * <p>Release accounting shape, as the coalesced-follower test: Postgres with the migrations, a real Redis counter store,
 * the durable journal, the reservation manifest, the reconcile applier and transaction-first settlement, and a real
 * organisation carrying a key cost rule at its scope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GatewayRequestIdHeaderTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String MODEL = "gpt-e2e-a";
    static final String HEADER = RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER;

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
        var journal = java.nio.file.Files.createTempDirectory("pointsman-identity-journal-");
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
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    private long stageCount(String stage) {
        return meters.find("gateway.journal.refusal.stage").tag("stage", stage).tag("path", "sync").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum();
    }

    // ----------------------------------------------------------------------------------------------------- served

    @Test
    void aServedSyncRequestReturnsTheUuidItsLedgerDispatchAndReservationRowsCarry() throws Exception {
        Tenant t = tenant("sync");
        String marker = "identity-sync-" + t.key();
        stubSync(marker);
        ResponseEntity<String> r = chat(marker, false, "caller-sync-1", null);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        UUID id = gatewayId(r);
        assertThat(r.getHeaders().getFirst(RequestCorrelationFilter.REQUEST_ID_HEADER))
                .as("X-Request-ID behaviour unchanged").isEqualTo("caller-sync-1");
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getRequestId()).as("the ledger row's identity is the header's").isEqualTo(id);
        assertThat(row.getClientRequestId()).isEqualTo("caller-sync-1");
        assertThat(dispatchRequestIds(t.key())).as("the dispatch carries the same identity").containsExactly(id);
        var res = reservations(t.ruleId());
        assertThat(res).hasSize(1);
        assertThat(res.get(0).get("request_id")).isEqualTo(id);
        assertThat(res.get(0).get("state")).isEqualTo("SETTLED");
    }

    @Test
    void aServedStreamCarriesTheHeaderAndItsLedgerRowTheSameUuid() throws Exception {
        Tenant t = tenant("sse");
        String marker = "identity-sse-" + t.key();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                                + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}\n\n"
                                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n")));
        ResponseEntity<String> r = chat(marker, true, "caller-sse-1", null);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getContentType().toString()).startsWith("text/event-stream");
        UUID id = gatewayId(r);
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getRequestId()).isEqualTo(id);
        assertThat(dispatchRequestIds(t.key())).containsExactly(id);
    }

    // ------------------------------------------------------------------------------------------ pre-provider refusal

    @Test
    void aRequestRefusedAtJournalAdmissionReturnsTheUuidOfItsReleasedReservationAndNothingElse() throws Exception {
        Tenant t = tenant("refused");
        String marker = "identity-refused-" + t.key();
        stubSync(marker);
        long totalBefore = stageCount("total"), toRefusalBefore = stageCount("to_refusal");
        ResponseEntity<String> r;
        try (var saturated = JournalSaturation.saturate(journal)) {
            r = chat(marker, false, "caller-refused-1", null);
        }
        assertThat(stageCount("to_refusal") - toRefusalBefore).as("diagnostic stage timing recorded").isEqualTo(1);
        assertThat(stageCount("total") - totalBefore).isEqualTo(1);
        assertThat(meters.find("gateway.journal.refusal.stage").timers()).allSatisfy(timer ->
                assertThat(timer.getId().getTags()).extracting(io.micrometer.core.instrument.Tag::getKey)
                        .containsExactlyInAnyOrder("stage", "path", "outcome"));
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody()).contains("accounting_unavailable");
        UUID id = gatewayId(r);
        provider.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker)));
        assertThat(dispatchRequestIds(t.key())).as("no dispatch").isEmpty();
        var res = reservations(t.ruleId());
        assertThat(res).as("the refused request's reservation is joinable by the header alone").hasSize(1);
        assertThat(res.get(0).get("request_id")).isEqualTo(id);
        assertThat(res.get(0).get("state")).isEqualTo("RELEASED");
        assertThat(awaitRows(t.key(), 0)).as("any row it has carries the same identity and no charge")
                .allSatisfy(e -> {
                    assertThat(e.getRequestId()).isEqualTo(id);
                    assertThat(e.getCostUsd()).isEqualByComparingTo("0");
                });
    }

    @Test
    void aRequestRefusedBeforeAuthenticationStillCarriesTheHeader() {
        when(identityResolver.resolve(anyString())).thenReturn(Optional.empty());
        ResponseEntity<String> r = chat("identity-unauthenticated", false, "caller-401", null);
        assertThat(r.getStatusCode().value()).isEqualTo(401);
        gatewayId(r);
        assertThat(r.getHeaders().getFirst(RequestCorrelationFilter.REQUEST_ID_HEADER)).isEqualTo("caller-401");
    }

    // ------------------------------------------------------------------------------------- caller-controlled values

    @Test
    void aReusedCallerCorrelationIdNeverSharesAGatewayIdentity() throws Exception {
        Tenant t = tenant("reused");
        String marker = "identity-reused-" + t.key();
        stubSync(marker);
        ResponseEntity<String> first = chat(marker + "-1", false, "caller-reused", null);
        ResponseEntity<String> second = chat(marker + "-2", false, "caller-reused", null);
        UUID a = gatewayId(first), b = gatewayId(second);
        assertThat(a).isNotEqualTo(b);
        List<UsageEvent> rows = awaitRows(t.key(), 2);
        assertThat(rows).extracting(UsageEvent::getRequestId).containsExactlyInAnyOrder(a, b);
        assertThat(rows).extracting(UsageEvent::getClientRequestId).containsOnly("caller-reused");
    }

    @Test
    void aForgedIncomingGatewayIdIsIgnoredAndNeverKeysARow() throws Exception {
        Tenant t = tenant("forged");
        String marker = "identity-forged-" + t.key();
        stubSync(marker);
        UUID forged = UUID.randomUUID();
        ResponseEntity<String> r = chat(marker, false, "caller-forged", forged.toString());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        UUID id = gatewayId(r);
        assertThat(id).isNotEqualTo(forged);
        assertThat(onlyRow(awaitRows(t.key(), 1)).getRequestId()).isEqualTo(id);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where request_id = ?", Long.class, forged)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from counter_reservation where request_id = ?", Long.class, forged)).isZero();
    }

    // ------------------------------------------------------------------------------------------------------- helpers

    record Tenant(UUID key, UUID ruleId) { }

    private Tenant tenant(String name) {
        UUID key = UUID.randomUUID();
        UUID orgId = identityAdmin.createOrganization("identity-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, orgId, null, null, new IdentityBundle.Limits(5), IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        UUID ruleId = UUID.nameUUIDFromBytes(("identity-key-cost-" + key).getBytes());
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

    private void stubSync(String marker) {
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c1","object":"chat.completion","created":1700000000,"model":"%s",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""".formatted(MODEL))));
    }

    private ResponseEntity<String> chat(String content, boolean stream, String callerId, String forgedGatewayId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("identity-key"));
        if (callerId != null) headers.set(RequestCorrelationFilter.REQUEST_ID_HEADER, callerId);
        if (forgedGatewayId != null) headers.set(HEADER, forgedGatewayId);
        String body = "{\"model\":\"" + MODEL + "\",\"max_tokens\":100,\"stream\":" + stream
                + ",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    /** Exactly one value, a UUID. */
    private static UUID gatewayId(ResponseEntity<String> r) {
        List<String> values = r.getHeaders().get(HEADER);
        assertThat(values).as(HEADER + " present exactly once").isNotNull().hasSize(1);
        return UUID.fromString(values.get(0));
    }

    private List<UsageEvent> awaitRows(UUID key, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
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

    private List<UUID> dispatchRequestIds(UUID key) {
        return jdbc.queryForList("select request_id from provider_dispatches where api_key_id = ?", UUID.class, key);
    }

    /** The rule's manifest rows, waited on until none is ADMITTED. */
    private List<Map<String, Object>> reservations(UUID ruleId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        List<Map<String, Object>> rows = List.of();
        while (System.currentTimeMillis() < deadline) {
            rows = jdbc.queryForList("select request_id, state from counter_reservation where rule_id = ?", ruleId);
            if (!rows.isEmpty() && rows.stream().noneMatch(r -> "ADMITTED".equals(r.get("state")))) break;
            Thread.sleep(100);
        }
        return rows;
    }
}
