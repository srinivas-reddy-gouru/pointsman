package dev.pointsman.gateway.api;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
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
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * THE END-TO-END PROOF THAT THE RULES DECIDE: each pin makes a RULE tighter than the number the
 * admin surface recorded (a direct row edit plus a snapshot reload) and confirms the request is
 * refused AT THE RULE'S NUMBER - the rules are the only decider left, and these pins are what
 * the deletion of the column path rests on. The refusal's shape is asserted field by field: it
 * rides the same exception through the same handler the column path used, so a customer cannot
 * tell the retirement happened.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=rules-decide")
@ActiveProfiles("test")
class RulesDecideTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.ratelimit.rpm-window-millis", () -> "86400000");   // frozen: no refill mid-test
        registry.add("pointsman.ratelimit.tpm-window-millis", () -> "86400000");
        registry.add("pointsman.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // flat $1 / 1k
        registry.add("pointsman.auth.default-key.rate-limit-rpm", () -> "2");   // the anon consumer's cap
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
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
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
        RegistryFixture.registry().model("m-decide").alias("m-decide-nick")
                .model("m-economy").done()
                .install(providerRepo, modelRepo, modelRegistry);
    }

    private String keyWithTightenedOrgRule(IdentityAdminService.LimitSpec orgLimits,
                                           String metric, String ruleBudget) {
        return keyWithTightenedOrgRule(orgLimits, IdentityAdminService.LimitSpec.NONE,
                metric, ruleBudget);
    }

    /** An org with the given column limits, a key under it (with its own limits, so the tightest
     *  pin has two counters of the metric to choose between), and the org's {@code metric} rule
     *  tightened to {@code ruleBudget} DIRECTLY in the row - the column keeps its number. */
    private String keyWithTightenedOrgRule(IdentityAdminService.LimitSpec orgLimits,
                                           IdentityAdminService.LimitSpec keyLimits,
                                           String metric, String ruleBudget) {
        var org = admin.createOrganization("org-" + UUID.randomUUID(), orgLimits);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("decide-key", null, null,
                org.getId(), keyLimits, null, null, null, KeyKind.SERVICE, null));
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
                new IdentityAdminService.LimitSpec(100, null, null, null, null),
                new IdentityAdminService.LimitSpec(100, null, null, null, null),   // a SECOND rpm counter
                "rpm", "2");

        // THE HEADERS TELL THE TRUTH: the remaining is the RULE side's own number, and the
        // TIGHTEST one - the tightened rule of 2 governs, not the column's 100 (which would
        // have shown 99 here). This is the borrowed-column-values era ending.
        ResponseEntity<String> first = chat(key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getFirst("X-RateLimit-Remaining-Requests"))
                .as("rule-side, tightest: 2-cap post-reserve, never the column's 99")
                .isEqualTo("1");
        ResponseEntity<String> second = chat(key);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("0");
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
        // (The transition-era disagreement meter retired with the column path: there is no
        // second decider left to disagree with. The refusal itself is the whole assertion.)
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
    @DisplayName("A LIMIT SET THROUGH THE ADMIN SURFACE ENFORCES AT ITS NUMBER through the request path - the write produced a rule, and nothing else exists to enforce")
    void adminWrittenLimitEnforcesAtItsNumber() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                new IdentityAdminService.LimitSpec(2, null, null, null, null));
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("plain-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        String key = issued.rawKey();

        assertThat(chat(key).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(key).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat(key);
        assertThat(third.getStatusCode())
                .as("the admin-written 2 IS the enforced 2 - no tightening, no seeding, just the write")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
    }

    @Test
    @DisplayName("an admin-written BUDGET enforces through the request path - the wrong-window mutation must redden this")
    void adminWrittenBudgetEnforcesThroughTheRequestPath() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                new IdentityAdminService.LimitSpec(null, null, new BigDecimal("0.15"), null, null));
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("budget-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));

        ResponseEntity<String> refused = chat(issued.rawKey());
        assertThat(refused.getStatusCode())
                .as("the estimate (~$0.52 at $1/1k) exceeds the admin-written $0.15 - refused by "
                        + "the rule the write produced")
                .isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(refused.getBody()).contains("budget_exhausted");
    }

    @Test
    @DisplayName("THE ALIAS-BINDING PIN, RESTORED: a request naming an alias is governed by a rule naming the alias's TARGET - the resolved model, never the requested name")
    void aliasIsGovernedByARuleNamingItsTarget() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("alias-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        // an engine-only row (the admin surface for model-qualified rules is separate, named
        // work): rpm 2 on the TARGET model, at the org scope
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.nameUUIDFromBytes(("alias-pin-" + org.getId()).getBytes()),
                        Derivation.orgScopeId(org.getId()),
                        Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL, "m-decide"),
                        List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(2),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();

        // every request names the ALIAS; the rule names the TARGET. The alias resolves to the
        // target before the decision, so the rule governs - an alias cannot dodge its target's cap.
        assertThat(chatModel(issued.rawKey(), "m-decide-nick").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chatModel(issued.rawKey(), "m-decide-nick").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chatModel(issued.rawKey(), "m-decide-nick");
        assertThat(third.getStatusCode())
                .as("the third aliased request is refused by the rule naming the target")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
    }

    private ResponseEntity<String> chatModel(String key, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", "hi"))), headers),
                String.class);
    }

    @Test
    @DisplayName("the config-derived default-key limit enforces the same number through the request path - synthesized, no column left standing on the coverage rule")
    void defaultKeyLimitEnforcesTheSameNumberThroughTheRequestPath() {
        // rate remaining UNCHANGED BY VALUE: the rule's number is the same arithmetic the column
        // showed (cap 2, post-reserve 1 then 0) - and the header SHAPE holds: requests present,
        // tokens absent (no tpm configured, suppressed exactly as before)
        ResponseEntity<String> first = keylessChat();
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("1");
        assertThat(first.getHeaders().getFirst("X-RateLimit-Remaining-Tokens")).isNull();
        ResponseEntity<String> second = keylessChat();
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("0");
        ResponseEntity<String> third = keylessChat();

        // the configured rpm of two, enforced at the key level the anonymous consumer lives at -
        // and in the column path's exact shape
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(third.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("key");
        assertThat(third.getBody()).contains("rate_limit_error");
    }

    @Test
    @DisplayName("THE SOFT TIER END TO END: a WARN rule at 2 under a BLOCK at 4 - the warn fires and traffic proceeds, the headers name only the binding number, the block refuses at ITS number")
    void warnAtALowerNumberProceedsAndTheBlockRefusesAtTheHigher() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                new IdentityAdminService.LimitSpec(4, null, null, null, null));   // the BLOCK at 4
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("warn-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        // the WARN at 2: an engine-only row (the admin surface for warn rules is the same
        // separate, named work as the model-qualified ones)
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.nameUUIDFromBytes(("warn-pin-" + org.getId()).getBytes()),
                        Derivation.orgScopeId(org.getId()), Map.of(), List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(2),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.WARN,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();
        double before = warnedTotal();

        ResponseEntity<String> first = chat(issued.rawKey());
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getFirst("X-RateLimit-Remaining-Requests"))
                .as("NOT A HEADER for the warn: remaining reports the constraint that will "
                        + "actually stop the caller - the block's 3, never the warn's tighter 1")
                .isEqualTo("3");
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("past the warn's number the request PROCEEDS").isEqualTo(HttpStatus.OK);
        assertThat(warnedTotal()).as("and the warn fired - a counter, not a refusal")
                .isEqualTo(before + 1);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> fifth = chat(issued.rawKey());
        assertThat(fifth.getStatusCode())
                .as("the block refuses at ITS number, the higher one")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(fifth.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(fifth.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("0");
    }

    private double warnedTotal() {
        return meters.find("pointsman.limits.warned").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    /** An engine-only DEGRADE rule at the org scope (the admin surface for qualified rules is
     *  separate, named work): REQUESTS, over {@code budget} fall to {@code target}. */
    private void seedDegradeRule(UUID orgId, String seed, String model, String budget, String target) {
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.nameUUIDFromBytes((seed + orgId).getBytes()),
                        Derivation.orgScopeId(orgId),
                        model == null ? Map.of()
                                : Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL, model),
                        List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(budget),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.DEGRADE,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null, target)));
    }

    @Test
    @DisplayName("A CROSSED DEGRADE SERVES THE SUBSTITUTE, DISCLOSED - the fall is named in the response, and the substitute actually serves")
    void crossedDegradeServesTheSubstituteDisclosed() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("degrade-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        seedDegradeRule(org.getId(), "degrade-pin-", null, "2", "m-economy");
        ruleSnapshot.reload();

        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("over the number, traffic falls rather than fails").isEqualTo(HttpStatus.OK);
        assertThat(third.getHeaders().getFirst("X-Degraded"))
                .as("DISCLOSURE IS MANDATORY - a silent substitution is a lie about what served")
                .isEqualTo("m-decide->m-economy");
        assertThat(third.getBody())
                .as("the substitute ACTUALLY served - the provider echoed it")
                .contains("m-economy");
    }

    @Test
    @DisplayName("THE LAUNDERING PIN: a degrade target outside the caller's allow-set REFUSES and never serves - substitution reopens no door the allow-set closed")
    void degradeTargetOutsideTheAllowSetRefusesAndNeverServes() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        // the key may use ONLY m-decide: the degrade target is a DENIED model for this caller
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("laundry-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE,
                List.of("m-decide"), null, null, KeyKind.SERVICE, null));
        seedDegradeRule(org.getId(), "laundry-pin-", null, "2", "m-economy");
        ruleSnapshot.reload();

        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("the substitute re-enters the SAME resolution, where the allow-set refuses "
                        + "it exactly as if requested - the variable-swap mutation must redden "
                        + "this by serving it")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(third.getBody()).contains("m-economy");
        assertThat(third.getHeaders().getFirst("X-Degraded"))
                .as("nothing served, nothing disclosed as served").isNull();
    }

    @Test
    @DisplayName("A SECOND-HOP DEGRADE REFUSES, DISCLOSED: the substitute's own degrade rule is crossed and the hop is spent")
    void secondHopDegradeRefusesDisclosed() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("hop-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        seedDegradeRule(org.getId(), "hop-big-", "m-decide", "2", "m-economy");
        seedDegradeRule(org.getId(), "hop-economy-", "m-economy", "1", "m-third");
        ruleSnapshot.reload();

        // drain the economy rule's counter, then cross the big one
        assertThat(chatModel(issued.rawKey(), "m-economy").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("the hop is spent: refused rather than served past a crossed number")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(third.getHeaders().getFirst("X-Degraded"))
                .as("the disclosure says why")
                .isEqualTo("m-decide->m-economy refused: a second degrade crossed and the hop is spent");
    }

    @Test
    @DisplayName("A SESSION CAN BE HALTED, END TO END: the crossing 429s with the halt as its hint, the halt outlives the crossing, and sessionless traffic is untouched")
    void aSessionCanBeHaltedEndToEnd() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("halt-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        // engine-only row (the admin surface for qualified rules is the same separate work):
        // per (credential, session), 2 requests, then the session halts for 10 minutes
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.nameUUIDFromBytes(("halt-pin-" + org.getId()).getBytes()),
                        Derivation.orgScopeId(org.getId()), Map.of(),
                        List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL,
                                dev.pointsman.gateway.core.limit.LimitAttribute.SESSION),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(2),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.HALT_SESSION,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SESSION,
                        java.time.Duration.ofMinutes(10))));
        ruleSnapshot.reload();

        assertThat(chatSession(issued.rawKey(), "sess-e2e").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chatSession(issued.rawKey(), "sess-e2e").getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> crossing = chatSession(issued.rawKey(), "sess-e2e");
        assertThat(crossing.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(crossing.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(crossing.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("session");
        assertThat(crossing.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("the crossing's hint is the FULL halt: when it ends, not a jittered guess")
                .isEqualTo("600");

        // the halt outlives the crossing: refused by the MARKER, hint = the remaining halt
        ResponseEntity<String> halted = chatSession(issued.rawKey(), "sess-e2e");
        assertThat(halted.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(halted.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("session");
        assertThat(halted.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("key");
        assertThat(Long.parseLong(halted.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)))
                .isGreaterThan(0).isLessThanOrEqualTo(600);

        // no session header, no session governance: the same key proceeds freely
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> chatSession(String key, String sessionId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        headers.set("X-Session-Id", sessionId);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-decide",
                        "messages", List.of(Map.of("role", "user", "content", "hi"))), headers),
                String.class);
    }

    @Test
    @DisplayName("A RULE CREATED THROUGH THE DOOR ENFORCES AT ITS NUMBER through the request path - including the door's own after-commit reload, with no manual nudge")
    void aDoorCreatedRuleEnforcesThroughTheRequestPath() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("door-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));

        // the door's service half (its HTTP skin is pinned in HierarchyLimitsApiTest): a shared
        // rpm 2 at the org. DELIBERATELY no ruleSnapshot.reload() here - the door's after-commit
        // reload is part of what this pin holds.
        admin.createLimitRule("org", org.getId(), new IdentityAdminService.LimitRuleDraft(
                Map.of(), List.of(),
                dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(2),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK, null, null));

        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("the door-created 2 IS the enforced 2").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(third.getHeaders().getFirst("X-RateLimit-Scope")).isEqualTo("org");
    }

    @Test
    @DisplayName("AN UPDATED NUMBER ENFORCES through the request path - the door's update, with its own after-commit reload and no manual nudge")
    void anUpdatedNumberEnforcesThroughTheRequestPath() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("update-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        var draftAt = (java.util.function.Function<String, IdentityAdminService.LimitRuleDraft>)
                budget -> new IdentityAdminService.LimitRuleDraft(
                        Map.of(), List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(budget),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.BLOCK, null, null);

        var created = admin.createLimitRule("org", org.getId(), draftAt.apply("5"));
        admin.updateLimitRule("org", org.getId(), created.id(), draftAt.apply("2"));

        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(chat(issued.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> third = chat(issued.rawKey());
        assertThat(third.getStatusCode())
                .as("the UPDATED 2 enforces, not the created 5 - had the update not taken, "
                        + "this request and two more would pass")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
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
        // THE HEADERS TELL THE TRUTH: remaining_balance is the RULE side's number (the deciding
        // counter's 0.000001), not the ledger oracle's view of the column's $10
        assertThat(refused.getBody()).contains("\"remaining_balance\":\"0.000001\"");
    }

    // ── Review finding 8.3: the THROW exits reconcile too ─────────────────────────────────────

    /**
     * Admission reserves once, at attempt; every exit must reconcile that reservation to the
     * truth and release the concurrency slot. Four throw paths did not (the throttled refusal,
     * a guardrail violation, the buffered-stream rethrow, a synchronous throw out of the router):
     * the slot sat in the gauge until eviction and the token and cost estimates stayed burned for
     * the window and the calendar period, for calls that never reached a provider. One catch now
     * covers every throw after the reservation. These scenes live here rather than in a class of
     * their own because a new @SpringBootTest configuration is one more context in the estate's
     * single fork, which runs at the edge of its heap (the surefire.extraJvmArgs note in the pom);
     * this context already has Redis, the admin door, the rules store and a provider.
     */
    private record Tenant(UUID orgId, String key) { }

    /** An org with a requests rule, a tokens rule and a concurrency limit, and one key under it. */
    private Tenant tenantWithEveryLimit() {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                new IdentityAdminService.LimitSpec(100, 100_000, null, 5, null));
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("exit-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null));
        return new Tenant(org.getId(), issued.rawKey());
    }

    /** The org-level concurrency gauge, read the way SseAbortConcurrencyReleaseTest reads it. */
    private long slotsHeld(Tenant t) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(factory);
            redis.afterPropertiesSet();
            Long held = redis.opsForZSet().zCard("conc:org=" + t.orgId());
            return held == null ? 0 : held;
        } finally {
            factory.destroy();
        }
    }

    private ResponseEntity<String> chatContent(String key, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-decide",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }

    private static long header(ResponseEntity<String> r, String name) {
        String v = r.getHeaders().getFirst(name);
        assertThat(v).as("%s rides the response", name).isNotNull();
        return Long.parseLong(v);
    }

    /** Equal-length prompts, so both estimate the same tokens; one carries an OpenAI-shaped
     *  key that the always-on {@code secrets} guardrail (enforce) blocks at the input stage. */
    private static final String ALLOWED_PROMPT = "please summarise this note in one sentence for me thanks x";
    private static final String BLOCKED_PROMPT = "please use sk-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123 for me thanks";

    @Test
    @DisplayName("8.3: a guardrail-blocked request gives back its tokens and its slot, and keeps its request burn")
    void guardrailBlockRefundsTokensReleasesSlotAndKeepsTheRequestBurn() {
        assertThat(BLOCKED_PROMPT).hasSameSizeAs(ALLOWED_PROMPT);
        // THE CONTROL: a tenant that was never blocked makes the allowed request once. Its headers
        // are the baseline, so the estimate never has to be known here.
        Tenant control = tenantWithEveryLimit();
        ResponseEntity<String> baseline = chatContent(control.key(), ALLOWED_PROMPT);
        assertThat(baseline.getStatusCode()).isEqualTo(HttpStatus.OK);
        long requestsAfterOne = header(baseline, "X-RateLimit-Remaining-Requests");
        long tokensAfterOne = header(baseline, "X-RateLimit-Remaining-Tokens");

        // THE SUBJECT: blocked first, then the same allowed request.
        Tenant subject = tenantWithEveryLimit();
        ResponseEntity<String> refused = chatContent(subject.key(), BLOCKED_PROMPT);
        assertThat(refused.getStatusCode().value())
                .as("the secrets guardrail blocked it: %s", refused.getBody()).isEqualTo(400);
        // The slot was taken before the guardrail ran; the throw must give it back. Before the fix
        // it sat in the gauge until the ten-minute eviction - a tenant at concurrency N who sent
        // N blocked prompts was locked out for that long.
        assertThat(slotsHeld(subject))
                .as("the concurrency slot is released on the guardrail-violation exit").isZero();

        ResponseEntity<String> after = chatContent(subject.key(), ALLOWED_PROMPT);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.OK);
        // TOKENS: the blocked request's estimate is refunded - the subject reads what the control
        // read (the windows are frozen; a token of slack covers the bucket's day-long refill).
        // Before the fix this read one whole estimate lower, and stayed there for the window.
        assertThat(header(after, "X-RateLimit-Remaining-Tokens"))
                .as("a blocked request leaves no tokens burned")
                .isBetween(tokensAfterOne - 1, tokensAfterOne + 1);
        // REQUESTS: THE BURN STANDS. A blocked request was still a request; the count is the
        // retry-storm defense (the engine's "requests cost one", five-axis-plan N-3), and a
        // blanket refund would undo that ruling. The subject has made two requests, the control one.
        assertThat(header(after, "X-RateLimit-Remaining-Requests"))
                .as("the request burn on a blocked request is deliberate and survives the refund")
                .isEqualTo(requestsAfterOne - 1);
    }

    @Test
    @DisplayName("8.3: a throttled refusal thrown inside the concurrency slot gives the slot back")
    void throttledRefusalReleasesTheSlot() {
        Tenant subject = tenantWithEveryLimit();
        // An engine-only THROTTLE rule at the org: one request per window. The second request
        // derives a wait past the platform's hold ceiling, so it is refused with the derived wait
        // as the hint - thrown INSIDE the concurrency slot, where the hold is designed to happen,
        // which is the exit that leaked the slot.
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(
                new dev.pointsman.gateway.core.limit.LimitRule(
                        UUID.nameUUIDFromBytes(("throttle-exit-" + subject.orgId()).getBytes()),
                        Derivation.orgScopeId(subject.orgId()),
                        Map.of(), List.of(),
                        dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal(1),
                        new dev.pointsman.gateway.core.limit.LimitWindow(
                                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                        dev.pointsman.gateway.core.limit.LimitAction.THROTTLE,
                        dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();

        assertThat(chatContent(subject.key(), ALLOWED_PROMPT).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> throttled = chatContent(subject.key(), ALLOWED_PROMPT);
        assertThat(throttled.getStatusCode())
                .as("the second request is refused by the throttle: %s", throttled.getBody())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(throttled.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))
                .as("a throttled refusal carries its derived wait").isNotBlank();
        assertThat(slotsHeld(subject))
                .as("the concurrency slot is released on the throttled-refusal exit").isZero();
    }

    // ── Review finding G05 (September 2026): the window between admit() and its guard ────────

    private ResponseEntity<String> chatWithHeaders(String key, String content, Map<String, String> extra) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        extra.forEach(headers::set);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-decide",
                        "messages", List.of(Map.of("role", "user", "content", content))), headers),
                String.class);
    }

    /**
     * Inverted from the reviewer's ReviewGatewayLaunchTest#invalidTaskTypeLeavesAcquiredSlotUnreleased,
     * in this class's idiom (the Redis gauge and the remaining-limit headers, not a mocked slot).
     * admit() returned at the top of the method and the try whose catch calls abandon() opened
     * fifty-seven lines later, with X-Task-Type parsed in between: an unknown value threw its 400 from outside
     * the guard, so the slot sat in the gauge until the ten-minute eviction and the token estimate
     * stayed burned for the window. The parse now happens before admission, beside X-Route-Mode,
     * which already worked this way - so a malformed header costs nothing, not even the request
     * burn, exactly as a malformed X-Route-Mode never did.
     */
    @Test
    @DisplayName("G05: an invalid X-Task-Type is refused with nothing acquired: no slot held, no tokens burned")
    void invalidTaskTypeHoldsNoSlotAndBurnsNoReservation() {
        Tenant control = tenantWithEveryLimit();
        ResponseEntity<String> baseline = chatContent(control.key(), ALLOWED_PROMPT);
        assertThat(baseline.getStatusCode()).isEqualTo(HttpStatus.OK);
        long requestsAfterOne = header(baseline, "X-RateLimit-Remaining-Requests");
        long tokensAfterOne = header(baseline, "X-RateLimit-Remaining-Tokens");

        Tenant subject = tenantWithEveryLimit();
        ResponseEntity<String> refused = chatWithHeaders(subject.key(), ALLOWED_PROMPT,
                Map.of("X-Task-Type", "not-a-real-task"));
        assertThat(refused.getStatusCode().value())
                .as("an unknown task type is a 400 with the menu: %s", refused.getBody()).isEqualTo(400);
        assertThat(refused.getBody()).contains("X-Task-Type");
        assertThat(slotsHeld(subject))
                .as("the concurrency slot is not held after the invalid-header refusal").isZero();

        ResponseEntity<String> after = chatContent(subject.key(), ALLOWED_PROMPT);
        assertThat(after.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(header(after, "X-RateLimit-Remaining-Tokens"))
                .as("a refused header leaves no tokens burned")
                .isBetween(tokensAfterOne - 1, tokensAfterOne + 1);
        assertThat(header(after, "X-RateLimit-Remaining-Requests"))
                .as("a malformed header is refused before admission, so it is not a counted request "
                        + "(the X-Route-Mode precedent)")
                .isEqualTo(requestsAfterOne);
    }

    /**
     * The same window, pinned as behaviour-preserving for the two parsers that moved with the
     * task-type parse: an unknown X-Temperature-Mode or X-Context-Mode is null (the configured
     * default), never a throw, and the request settles normally - slot released, reservation
     * reconciled to what was served.
     */
    @Test
    @DisplayName("G05: malformed X-Temperature-Mode and X-Context-Mode still fall back to the defaults and settle")
    void malformedModeHeadersStillFallBackAndSettle() {
        Tenant control = tenantWithEveryLimit();
        ResponseEntity<String> baseline = chatContent(control.key(), ALLOWED_PROMPT);
        long tokensAfterOne = header(baseline, "X-RateLimit-Remaining-Tokens");
        long requestsAfterOne = header(baseline, "X-RateLimit-Remaining-Requests");

        Tenant subject = tenantWithEveryLimit();
        ResponseEntity<String> served = chatWithHeaders(subject.key(), ALLOWED_PROMPT,
                Map.of("X-Temperature-Mode", "lukewarm", "X-Context-Mode", "vibes"));
        assertThat(served.getStatusCode()).as(served.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(slotsHeld(subject)).as("a served request gives its slot back").isZero();
        assertThat(header(served, "X-RateLimit-Remaining-Tokens"))
                .isBetween(tokensAfterOne - 1, tokensAfterOne + 1);
        assertThat(header(served, "X-RateLimit-Remaining-Requests")).isEqualTo(requestsAfterOne);
    }
}
