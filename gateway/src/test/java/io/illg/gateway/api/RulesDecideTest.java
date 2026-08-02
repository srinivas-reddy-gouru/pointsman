package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.core.store.Derivation;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.registry.admin.RegistryModelRepository;
import io.illg.gateway.registry.admin.RegistryProviderRepository;
import io.illg.gateway.routing.PipelineFixtures.RegistryFixture;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE FLIP'S END-TO-END PROOF: admission is decided by the rule counters. Each pin makes a RULE
 * tighter than its column (a direct row edit the dual-write would never produce, plus a snapshot
 * reload) and confirms the request is refused AT THE RULE'S NUMBER while the column would have
 * admitted - so the refusal can only have come from the rule side. The refusal's shape is
 * asserted field by field: it rides the same exception through the same handler the column path
 * used, and a customer must not be able to tell which side refused them.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.test.context-fork=rules-decide")
@ActiveProfiles("test")
class RulesDecideTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("illg.redis.enabled", () -> "true");
        registry.add("illg.redis.cache.host", REDIS::getHost);
        registry.add("illg.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.redis.counter.host", REDIS::getHost);
        registry.add("illg.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.ratelimit.rpm-window-millis", () -> "86400000");   // frozen: no refill mid-test
        registry.add("illg.ratelimit.tpm-window-millis", () -> "86400000");
        registry.add("illg.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // flat $1 / 1k
        registry.add("illg.auth.default-key.rate-limit-rpm", () -> "2");   // the anon consumer's cap
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired LimitRuleSnapshot ruleSnapshot;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void setUp() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-decide").done().install(providerRepo, modelRepo, modelRegistry);
    }

    /** An org with the given column limits, a key under it, and the org's {@code metric} rule
     *  tightened to {@code ruleBudget} DIRECTLY in the row - the column keeps its number. */
    private String keyWithTightenedOrgRule(IdentityAdminService.LimitSpec orgLimits,
                                           String metric, String ruleBudget) {
        var org = admin.createOrganization("org-" + UUID.randomUUID(), orgLimits);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("decide-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null));
        int updated = jdbc.update("update limit_rules set budget = ? where id = ?",
                new BigDecimal(ruleBudget), Derivation.limitRuleId("org", metric, org.getId()));
        assertThat(updated).as("the projected org %s rule exists to tighten", metric).isEqualTo(1);
        ruleSnapshot.reload();
        return issued.rawKey();
    }

    private ResponseEntity<String> chat(String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-decide",
                        "messages", List.of(Map.of("role", "user", "content", "hi"))), headers),
                String.class);
    }

    @Test
    @DisplayName("A REFUSAL COMES FROM THE RULE SIDE: rpm rule 2 under column 100 - the third request is 429 at the RULE'S number, in the column path's exact shape")
    void ruleTighterThanColumnRefusesAtTheRulesNumber() {
        String key = keyWithTightenedOrgRule(
                new IdentityAdminService.LimitSpec(100, null, null, null, null), "rpm", "2");

        assertThat(chat(key).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(key).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat(key);

        // refused at 2, where the column's 100 would have admitted: only the rules can have decided
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // THE SHAPE PIN: the same exception through the same handler the column path used -
        // status, headers, and body field by field
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(third.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("org");
        assertThat(third.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("0");
        assertThat(third.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
        assertThat(third.getBody())
                .contains("rate_limit_error")
                .contains("rate_limit_exceeded")
                .contains("Rate limit exceeded on rpm (org scope).");

        // counted loudly: after the flip a disagreement is a divergence the estate does not cover
        var disagreement = meters.find("illg.limits.decide.disagreement")
                .tag("direction", "rule_refused_column_admitted").counter();
        assertThat(disagreement).isNotNull();
        assertThat(disagreement.count()).isGreaterThan(0);
    }

    private ResponseEntity<String> keylessChat() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);   // no Authorization: the anonymous consumer
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-decide",
                        "messages", List.of(Map.of("role", "user", "content", "hi"))), headers),
                String.class);
    }

    @Test
    @DisplayName("the config-derived default-key limit enforces the same number through the request path - synthesized, no column left standing on the coverage rule")
    void defaultKeyLimitEnforcesTheSameNumberThroughTheRequestPath() {
        assertThat(keylessChat().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(keylessChat().getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = keylessChat();

        // the configured rpm of two, enforced at the key level the anonymous consumer lives at -
        // and in the column path's exact shape
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(third.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("key");
        assertThat(third.getBody()).contains("rate_limit_error");
    }

    @Test
    @DisplayName("the budget gate decides from the rules too: a tightened cost rule refuses 402 where the column's budget would admit")
    void tightenedCostRuleRefusesWhereColumnWouldAdmit() {
        String key = keyWithTightenedOrgRule(
                new IdentityAdminService.LimitSpec(null, null, new BigDecimal("10.00"), null, null),
                "budget", "0.000001");

        ResponseEntity<String> refused = chat(key);

        // the rule's micro-budget refuses instantly; the column's $10 would have admitted -
        // and the 402 rides the ladder's own path, so its shape and side effects are unchanged
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(refused.getBody()).contains("budget_exhausted");
    }
}
