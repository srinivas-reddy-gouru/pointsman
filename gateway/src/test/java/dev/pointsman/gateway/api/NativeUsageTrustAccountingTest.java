package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Native usage trust (20 October 2026) through the REAL controller, settlement and stores: Postgres with the
 * migrations, a real Redis counter store, the durable journal, the reservation manifest and transaction-first
 * settlement, an organisation key with a cost rule and a concurrency limit of ONE (so a leaked slot fails the next
 * request). The three required reproductions are sent sync and SSE; each must leave exactly one usage row and one
 * dispatch, both ESTIMATED, booked at no less than admission reserved and priced at the declared rates, never OBSERVED,
 * never a refund. The provider's valid usage stays OBSERVED and exact.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NativeUsageTrustAccountingTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    static final String GPT = "gpt-trust-a";
    static final String HAIKU = "claude-haiku-5-5";
    static final String SONNET = "claude-sonnet-5-5";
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
        var journal = java.nio.file.Files.createTempDirectory("pointsman-trust-journal-");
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
        for (String m : List.of(GPT, HAIKU, SONNET)) {
            registry.add("pointsman.pricing.models." + m + ".input-per-1k", () -> "1.0");
            registry.add("pointsman.pricing.models." + m + ".output-per-1k", () -> "2.0");
        }
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired UsageEventRepository usageEvents;
    @Autowired JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    @MockitoBean IdentityResolver identityResolver;

    // ── native fixtures ──────────────────────────────────────────────────────────────────────────────────

    static final String REASONING = "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,"
            + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}";
    static final String SPLIT = "{\"prompt_tokens\":40,\"completion_tokens\":38,\"total_tokens\":78,"
            + "\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":43}";
    static final String VALID = "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}";
    static final String CLAUDE_SPLIT = "{\"input_tokens\":40,\"output_tokens\":33,\"cache_creation_input_tokens\":3,"
            + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}";

    // ── U01 / U02: chat completions ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("U01 sync: 13 reasoning inside 8 completion is ESTIMATED, booked at the reservation, never OBSERVED")
    void reasoningContradictionSync() throws Exception {
        Tenant t = tenant("u01-sync");
        stubChatSync(t.marker(), REASONING);
        ResponseEntity<String> r = chat(GPT, t.marker(), false);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        JsonNode usage = JSON.readTree(r.getBody()).get("usage");
        assertThat(usage.get("x_pointsman_usage_unverified").asText()).startsWith("reasoning_exceeds_completion");
        assertThat(usage.get("x_pointsman_estimated").asBoolean()).isTrue();
        assertThat(JSON.readTree(r.getBody()).at("/choices/0/message/content").asText()).isEqualTo("Answer: 7");
        assertBookedUntrusted(t, 40, 21);
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("U01 SSE: the same contradiction on a stream settles ESTIMATED exactly once")
    void reasoningContradictionStream() throws Exception {
        Tenant t = tenant("u01-sse");
        stubChatStream(t.marker(), REASONING);
        ResponseEntity<String> r = chat(GPT, t.marker(), true);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).contains("x_pointsman_usage_unverified").contains("[DONE]").contains("Answer: 7");
        assertBookedUntrusted(t, 40, 21);
        assertNextRequestAdmitted(t);
    }

    @Test
    @DisplayName("U02 sync + SSE: a cache miss larger than the prompt is ESTIMATED")
    void cacheSplitContradiction() throws Exception {
        Tenant t = tenant("u02-sync");
        stubChatSync(t.marker(), SPLIT);
        assertThat(chat(GPT, t.marker(), false).getStatusCode().value()).isEqualTo(200);
        assertBookedUntrusted(t, 43, 38);
        Tenant s = tenant("u02-sse");
        stubChatStream(s.marker(), SPLIT);
        assertThat(chat(GPT, s.marker(), true).getStatusCode().value()).isEqualTo(200);
        assertBookedUntrusted(s, 43, 38);
    }

    // ── U03: Messages ───────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "U03 {0}: cache creation 3 with 7 + 7 parts is ESTIMATED, sync and SSE")
    @ValueSource(strings = {HAIKU, SONNET})
    void cacheCreationContradiction(String model) throws Exception {
        Tenant t = tenant("u03-sync-" + model);
        stubMessagesSync(t.marker(), CLAUDE_SPLIT);
        ResponseEntity<String> r = chat(model, t.marker(), false);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(JSON.readTree(r.getBody()).at("/choices/0/message/content").asText()).isEqualTo("Answer: 7");
        // input 40 + the conservative 14 written = 54 prompt tokens; output 33
        assertBookedUntrusted(t, 54, 33);
        Tenant s = tenant("u03-sse-" + model);
        stubMessagesStream(s.marker(), CLAUDE_SPLIT);
        ResponseEntity<String> sse = chat(model, s.marker(), true);
        assertThat(sse.getStatusCode().value()).isEqualTo(200);
        assertThat(sse.getBody()).contains("x_pointsman_usage_unverified");
        assertBookedUntrusted(s, 54, 33);
    }

    // ── U04: the provider's valid usage is the bill ─────────────────────────────────────────────────────

    @Test
    @DisplayName("U04: valid usage stays OBSERVED and exact, sync and SSE (no floor, no marker)")
    void validUsageIsObservedAndExact() throws Exception {
        for (boolean stream : new boolean[] {false, true}) {
            Tenant t = tenant("u04-" + stream);
            if (stream) stubChatStream(t.marker(), VALID); else stubChatSync(t.marker(), VALID);
            ResponseEntity<String> r = chat(GPT, t.marker(), stream);
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(r.getBody()).doesNotContain("x_pointsman_usage_unverified");
            UsageEvent row = onlyRow(awaitRows(t.key(), 1));
            assertThat(row.getUsageProvenance()).isEqualTo("OBSERVED");
            assertThat(row.getPromptTokens()).isEqualTo(40);
            assertThat(row.getCompletionTokens()).isEqualTo(8);
            assertThat(row.getCostUsd()).isEqualByComparingTo(price(40, 8));
            Map<String, Object> d = onlyDispatch(t.key());
            assertThat(d.get("outcome")).isEqualTo("OBSERVED");
            assertThat(d.get("usage_provenance")).isEqualTo("OBSERVED");
        }
    }

    // ── U08: cancellation of an untrusted stream settles once and releases the slot ─────────────────────

    @Test
    @DisplayName("U08: a client cancelling an untrusted stream settles exactly once, never OBSERVED, and frees its slot")
    void cancellationSettlesOnceAndReleases() throws Exception {
        Tenant t = tenant("u08-cancel");
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(t.marker()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withChunkedDribbleDelay(8, 3000).withBody(streamBody(REASONING))));
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(body(GPT, t.marker(), true))).build();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            in.read(new byte[16]);   // the stream has started; the usage chunk has not arrived
        }
        List<UsageEvent> rows = awaitRows(t.key(), 1);
        assertThat(rows).as("exactly one settlement").hasSize(1);
        assertThat(rows.get(0).getUsageProvenance()).as("an unread or untrusted usage is never OBSERVED").isNotEqualTo("OBSERVED");
        assertNextRequestAdmitted(t);
    }

    // ── assertions ──────────────────────────────────────────────────────────────────────────────────────

    /** One row and one dispatch, both ESTIMATED; booked at no less than the reinterpretation AND the reservation. */
    private void assertBookedUntrusted(Tenant t, int reinterpretedPrompt, int reinterpretedCompletion) throws Exception {
        UsageEvent row = onlyRow(awaitRows(t.key(), 1));
        assertThat(row.getUsageProvenance()).as("an untrusted provider usage is never OBSERVED").isEqualTo("ESTIMATED");
        assertThat(row.getPromptTokens()).isGreaterThanOrEqualTo(reinterpretedPrompt);
        assertThat(row.getCompletionTokens()).as("booked at no less than the output reservation (max_tokens)")
                .isEqualTo(Math.max(reinterpretedCompletion, MAX_TOKENS));
        assertThat(row.getCostUsd()).as("priced at the declared rates, never zero")
                .isEqualByComparingTo(price(row.getPromptTokens(), row.getCompletionTokens()));
        assertThat(row.getCostUsd().signum()).isPositive();
        Map<String, Object> d = onlyDispatch(t.key());
        assertThat(d.get("outcome")).isEqualTo("ESTIMATED");
        assertThat(d.get("usage_provenance")).isEqualTo("ESTIMATED");
        assertThat(((Number) d.get("prompt_tokens")).intValue()).isEqualTo(row.getPromptTokens());
        assertThat(((Number) d.get("completion_tokens")).intValue()).isEqualTo(row.getCompletionTokens());
        assertThat((BigDecimal) d.get("cost_usd")).isEqualByComparingTo(row.getCostUsd());
        List<Map<String, Object>> res = reservations(t.ruleId());
        assertThat(res).hasSize(1);
        assertThat(res.get(0).get("state")).as("settled, not released: the reservation is not refunded").isEqualTo("SETTLED");
    }

    /** The key's concurrency limit is ONE: a slot the previous request leaked would refuse this one. */
    private void assertNextRequestAdmitted(Tenant t) throws Exception {
        String marker = t.marker() + "-next";
        stubChatSync(marker, VALID);
        assertThat(chat(GPT, marker, false).getStatusCode().value()).as("the slot came back").isEqualTo(200);
    }

    private static BigDecimal price(int prompt, int completion) {
        return BigDecimal.valueOf(prompt).multiply(BigDecimal.ONE).add(BigDecimal.valueOf(completion).multiply(BigDecimal.valueOf(2)))
                .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────────

    record Tenant(UUID key, UUID ruleId, String marker) { }

    private Tenant tenant(String name) {
        UUID key = UUID.randomUUID();
        UUID orgId = identityAdmin.createOrganization("trust-" + name + "-" + key,
                dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec.NONE).getId();
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(
                key, true, orgId, null, null, new IdentityBundle.Limits(1), IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of())));
        UUID ruleId = UUID.nameUUIDFromBytes(("trust-key-cost-" + key).getBytes(StandardCharsets.UTF_8));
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
        return new Tenant(key, ruleId, "trust-" + name + "-" + key);
    }

    private static String token() {
        return dev.pointsman.gateway.identity.TestTokens.token("trust-key");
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

    private void stubChatSync(String marker, String usage) {
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":1700000000,\"model\":\"" + GPT + "\","
                                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Answer: 7\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":" + usage + "}")));
    }

    private static String streamBody(String usage) {
        return "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + GPT
                + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Answer: 7\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + GPT
                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + GPT
                + "\",\"choices\":[],\"usage\":" + usage + "}\n\n"
                + "data: [DONE]\n\n";
    }

    private void stubChatStream(String marker, String usage) {
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody(streamBody(usage))));
    }

    private void stubMessagesSync(String marker, String usage) {
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + HAIKU + "\","
                                + "\"content\":[{\"type\":\"text\",\"text\":\"Answer: 7\"}],\"stop_reason\":\"end_turn\","
                                + "\"stop_sequence\":null,\"usage\":" + usage + "}")));
    }

    private void stubMessagesStream(String marker, String usage) {
        String start = usage.replace("\"output_tokens\":33", "\"output_tokens\":1");
        provider.stubFor(post(urlEqualTo("/v1/messages")).withRequestBody(containing(marker))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(
                        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                                + "\"role\":\"assistant\",\"model\":\"" + HAIKU + "\",\"content\":[],\"stop_reason\":null,"
                                + "\"stop_sequence\":null,\"usage\":" + start + "}}\n\n"
                                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,"
                                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                                + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Answer: 7\"}}\n\n"
                                + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                                + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":33}}\n\n"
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
            rows = jdbc.queryForList("select outcome, usage_provenance, prompt_tokens, completion_tokens, cost_usd "
                    + "from provider_dispatches where api_key_id = ?", key);
            if (!rows.isEmpty() && rows.stream().noneMatch(r -> "UNKNOWN".equals(r.get("outcome")))) break;
            Thread.sleep(100);
        }
        assertThat(rows).as("exactly one physical send").hasSize(1);
        return rows.get(0);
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
