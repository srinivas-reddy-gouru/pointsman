package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

import java.io.InputStream;
import java.math.BigDecimal;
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
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * CLAUDE STREAMED REDACTION, ON THE HTTP PATH (20 October 2026). Spring AI 1.1.8's stream decoder refuses a
 * {@code redacted_thinking} content block (its content-block registry has no such type), so a streamed redacted block is
 * an UNSUPPORTED boundary of the pinned SDK - adding support is out of scope. What this pins is that the REAL gateway
 * turns it into an explicit failure and never a quiet success, for both prepared Claude profiles: no {@code [DONE]}, no
 * successful finish, an in-band (or pre-commit) error, the redacted data never reaching the client, exactly one
 * settlement that is never OBSERVED and never refunds a send that left, the concurrency slot back, and no cached copy
 * of the failure served to the next caller. A text prefix sent before the boundary cannot be retracted; it is recorded,
 * and the stream still ends in the error. A client cancelling at the boundary settles once.
 *
 * <p>The cache is ON here (it would serve a stored copy to the repeat request if the failure had been cached as a
 * success). The reward path is not exercised (no bandit decision in this profile); a stream reports its success reward
 * only from its clean completion, which an errored stream never reaches.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithSemanticCache
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClaudeStreamedRedactionTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String REDACTED_DATA = "EuQBCkYIBhgCKkDREDACTEDSENTINEL0000";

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
        var journal = java.nio.file.Files.createTempDirectory("pointsman-redaction-journal-");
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
        for (String m : List.of("claude-haiku-5-5", "claude-sonnet-5-5")) {
            registry.add("pointsman.pricing.models." + m + ".input-per-1k", () -> "1.0");
            registry.add("pointsman.pricing.models." + m + ".output-per-1k", () -> "2.0");
        }
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired UsageEventRepository usageEvents;
    @Autowired JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    @MockitoBean IdentityResolver identityResolver;

    @ParameterizedTest(name = "S01 {0}: a redacted block FIRST is an explicit failure, never a quiet success")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    void redactedFirst(String model) throws Exception {
        awaitHealthy(model);
        Tenant t = tenant("s01-" + model);
        stub(t.marker(), model, false, 0);
        ResponseEntity<String> r = chat(model, t.marker());
        assertExplicitFailure(r);
        assertSettledOnceNeverObserved(t);
        assertNotServedFromCache(t, model);
    }

    @ParameterizedTest(name = "S02 {0}: a redacted block AFTER a text prefix ends in the error; the prefix is recorded")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    void redactedAfterPrefix(String model) throws Exception {
        awaitHealthy(model);
        Tenant t = tenant("s02-" + model);
        stub(t.marker(), model, true, 0);
        ResponseEntity<String> r = chat(model, t.marker());
        assertExplicitFailure(r);
        // Observed on the base (20 Oct 2026): the prefix MAY reach the client before the error, or be lost with it (the SDK
        // groups stream events; the decode failure can overtake a queued delta). Neither is a success: what is pinned is
        // that a prefix that did arrive precedes the error, and that nothing after the boundary is delivered.
        String body = r.getBody() == null ? "" : r.getBody();
        int prefix = body.indexOf("Working through it.");
        if (prefix >= 0) {
            assertThat(prefix).as("a prefix already sent precedes the error; it is not retracted").isLessThan(body.indexOf("\"error\""));
        }
        assertThat(body).as("nothing after the redacted block is delivered").doesNotContain("Answer: 7");
        assertSettledOnceNeverObserved(t);
        assertNotServedFromCache(t, model);
    }

    @ParameterizedTest(name = "S02 cancel {0}: a client leaving at the boundary settles once and frees its slot")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    void cancellationAtTheBoundary(String model) throws Exception {
        awaitHealthy(model);
        Tenant t = tenant("s02c-" + model);
        stub(t.marker(), model, true, 4000);   // the prefix arrives, the redacted block is held back
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(body(model, t.marker()))).build();
        HttpResponse<InputStream> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            in.read(new byte[16]);
        }
        assertSettledOnceNeverObserved(t);
        assertNextRequestAdmitted(t, model);
    }

    // ── assertions ──────────────────────────────────────────────────────────────────────────────────────

    private static void assertExplicitFailure(ResponseEntity<String> r) {
        String body = r.getBody() == null ? "" : r.getBody();
        assertThat(body).as("the redacted data never reaches the client").doesNotContain(REDACTED_DATA);
        assertThat(body).as("[DONE] means success; an errored stream never sends it").doesNotContain("[DONE]");
        assertThat(body).as("no successful finish").doesNotContain("\"finish_reason\":\"stop\"");
        assertThat(body).contains("\"error\"");
        if (r.getStatusCode().value() == 200) {
            assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("text/event-stream");
        } else {
            assertThat(r.getStatusCode().value()).as("a pre-commit failure is a provider error, never a success")
                    .isGreaterThanOrEqualTo(500);
        }
    }

    private UsageEvent assertSettledOnceNeverObserved(Tenant t) throws Exception {
        List<UsageEvent> rows = awaitRows(t.key(), 1);
        assertThat(rows).as("exactly one settlement").hasSize(1);
        UsageEvent row = rows.get(0);
        assertThat(row.getUsageProvenance()).isNotEqualTo("OBSERVED");
        List<Map<String, Object>> sent = List.of();
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            List<Map<String, Object>> d = jdbc.queryForList(
                    "select outcome, usage_provenance from provider_dispatches where api_key_id = ?", t.key());
            // a later hop refused before sending (NOT_SENT) is a dispatch that never left - observed on the base for one
            // profile; only sends that left count as physical sends
            sent = d.stream().filter(x -> !"NOT_SENT".equals(x.get("outcome"))).toList();
            if (!sent.isEmpty() && sent.stream().noneMatch(x -> "UNKNOWN".equals(x.get("outcome")) && x.get("usage_provenance") == null)) break;
            Thread.sleep(100);
        }
        assertThat(sent).as("exactly one physical send left").hasSize(1);
        assertThat(sent.get(0).get("outcome")).isNotEqualTo("OBSERVED");
        List<Map<String, Object>> res = reservations(t.ruleId());
        assertThat(res).hasSize(1);
        assertThat(res.get(0).get("state")).as("a send that left is charged, never released as unsent").isEqualTo("SETTLED");
        assertThat(row.getCostUsd()).as("never a negative or absent charge").isNotNull();
        assertThat(row.getCostUsd().compareTo(BigDecimal.ZERO)).isGreaterThanOrEqualTo(0);
        return row;
    }

    private void assertNotServedFromCache(Tenant t, String model) throws Exception {
        assertNextRequestAdmitted(t, model);   // the slot came back (concurrency limit ONE)
        int before = provider.findAll(postRequestedFor(urlEqualTo("/v1/messages")).withRequestBody(containing(t.marker()))).size();
        // The provider error may cool the Claude deployment down for a moment (a 503 "unavailable", not a cache hit): the repeat is
        // retried until it is dispatched again, and it must reach the provider - a cached copy of the failure would not.
        long deadline = System.currentTimeMillis() + 30_000;
        int after = before;
        while (System.currentTimeMillis() < deadline && after == before) {
            chat(model, t.marker());
            after = provider.findAll(postRequestedFor(urlEqualTo("/v1/messages")).withRequestBody(containing(t.marker()))).size();
            if (after == before) Thread.sleep(1_000);
        }
        assertThat(after).as("the repeat reached the provider: no cached copy of the failure was served").isEqualTo(before + 1);
    }

    /** The key's concurrency limit is ONE: a slot the failed stream leaked would refuse every next request of this key with a
     *  concurrency refusal. A provider error can ALSO cool the Claude deployment down for a moment (503
     *  all_allowed_models_unavailable, observed 20 Oct 2026) - that is retried until it clears; anything else must be a 200. */
    private void assertNextRequestAdmitted(Tenant t, String model) throws Exception {
        ResponseEntity<String> r = syncOk(t.marker() + "-next", model);
        assertThat(r.getStatusCode().value()).as("the slot came back: " + r.getBody()).isEqualTo(200);
    }

    /** Sends one stubbed sync Claude request until it is not a deployment-cooldown 503 (at most 45 s). */
    private ResponseEntity<String> syncOk(String marker, String model) throws Exception {
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"msg_2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + model + "\","
                                + "\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\","
                                + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}")));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token());
        long deadline = System.currentTimeMillis() + 45_000;
        while (true) {
            ResponseEntity<String> r = rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                    new HttpEntity<>("{\"model\":\"" + model + "\",\"max_tokens\":50,\"stream\":false,\"messages\":[{\"role\":"
                            + "\"user\",\"content\":\"" + marker + "\"}]}", headers), String.class);
            boolean cooling = r.getStatusCode().value() == 503 && String.valueOf(r.getBody()).contains("all_allowed_models_unavailable");
            if (!cooling || System.currentTimeMillis() > deadline) {
                return r;
            }
            Thread.sleep(1_000);
        }
    }

    /** A case starts from a healthy Claude deployment (its own throwaway tenant), so one case's cooldown cannot shape the next. */
    private void awaitHealthy(String model) throws Exception {
        tenant("health-" + model);
        ResponseEntity<String> r = syncOk("health-" + model + "-" + UUID.randomUUID(), model);
        assertThat(r.getStatusCode().value()).as("the Claude deployment is healthy before the case: " + r.getBody()).isEqualTo(200);
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────────

    record Tenant(UUID key, UUID ruleId, String marker) { }

    private Tenant tenant(String name) {
        UUID key = UUID.randomUUID();
        UUID orgId = identityAdmin.createOrganization("redaction-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, orgId, null, null, new IdentityBundle.Limits(1), IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        UUID ruleId = UUID.nameUUIDFromBytes(("redaction-key-cost-" + key).getBytes(StandardCharsets.UTF_8));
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
        return new Tenant(key, ruleId, "redaction-" + name + "-" + key);
    }

    private static String token() {
        return dev.pointsman.gateway.identity.TestTokens.token("redaction-key");
    }

    private static String body(String model, String content) {
        return "{\"model\":\"" + model + "\",\"max_tokens\":100,\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}]}";
    }

    private ResponseEntity<String> chat(String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token());
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(body(model, content), headers), String.class);
    }

    /** A native Messages stream with a redacted thinking block, first or after a text prefix. */
    private void stub(String marker, String model, boolean prefixFirst, int dribbleMs) {
        StringBuilder sse = new StringBuilder();
        sse.append(ev("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                + "\"role\":\"assistant\",\"model\":\"" + model + "\",\"content\":[],\"stop_reason\":null,"
                + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":40,\"output_tokens\":1}}}"));
        int index = 0;
        if (prefixFirst) {
            sse.append(ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                    + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"));
            sse.append(ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                    + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Working through it.\\n\"}}"));
            sse.append(ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"));
            index = 1;
        }
        sse.append(ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
                + ",\"content_block\":{\"type\":\"redacted_thinking\",\"data\":\"" + REDACTED_DATA + "\"}}"));
        sse.append(ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}"));
        sse.append(ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":" + (index + 1)
                + ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"));
        sse.append(ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + (index + 1)
                + ",\"delta\":{\"type\":\"text_delta\",\"text\":\"Answer: 7\"}}"));
        sse.append(ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + (index + 1) + "}"));
        sse.append(ev("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":33}}"));
        sse.append(ev("message_stop", "{\"type\":\"message_stop\"}"));
        var response = aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(sse.toString());
        if (dribbleMs > 0) {
            response = response.withChunkedDribbleDelay(12, dribbleMs);
        }
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker)).willReturn(response));
    }

    private static String ev(String type, String data) {
        return "event: " + type + "\ndata: " + data + "\n\n";
    }

    private List<UsageEvent> awaitRows(UUID key, int atLeast) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline
                && usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).count() < atLeast) {
            Thread.sleep(100);
        }
        Thread.sleep(1_000);
        return usageEvents.findAll().stream().filter(e -> key.equals(e.getApiKeyId())).toList();
    }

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
