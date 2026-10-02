package dev.pointsman.gateway.quality;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review 07, R1 and R6, through the REAL request path (key auth, admission, limit rules on Redis, the router, the
 * controller, the cascade). The proof is the provider's own request log: a forbidden destination receives ZERO calls,
 * not a response error after a call.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=quality-execution-safety",
        "pointsman.auth.require-virtual-key=true",
        "pointsman.quality.enabled=true",
        "pointsman.quality.aux.enabled=true",
        "pointsman.quality.aux.account-id=ops-safety",
        "pointsman.quality.aux.max-calls=100",
        "pointsman.quality.aux.max-spend-micros=10000000",
        "pointsman.quality.aux.max-unknown-micros=10000000",
        "pointsman.quality.aux.max-concurrent=4",
        "pointsman.quality.aux.max-attempt-micros=1000000",
        "pointsman.quality.cascade.enabled=true",
        "pointsman.quality.cascade.groups=qsafe",
        "pointsman.quality.cascade.verifier=json-fields:total",
        "pointsman.quality.cascade.max-stage-micros=1000000",
        "pointsman.routing.groups.qsafe.strategy=quality-guarded",
        "pointsman.routing.groups.qsafe.candidates[0].provider=openai",
        "pointsman.routing.groups.qsafe.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.qsafe.candidates[1].provider=openai",
        "pointsman.routing.groups.qsafe.candidates[1].model=gpt-4o",
        "pointsman.routing.groups.qguard.strategy=quality-guarded",
        "pointsman.routing.groups.qguard.candidates[0].provider=openai",
        "pointsman.routing.groups.qguard.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.qguard.candidates[1].provider=openai",
        "pointsman.routing.groups.qguard.candidates[1].model=gpt-4o",
        "pointsman.routing.groups.qlegacy.strategy=priority",
        "pointsman.routing.groups.qlegacy.candidates[0].provider=openai",
        "pointsman.routing.groups.qlegacy.candidates[0].model=gpt-4o"})
@ActiveProfiles("test")
class QualityExecutionSafetyEndToEndTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    static final AtomicBoolean PROMOTED = new AtomicBoolean();
    static final String PROSE = "the total is probably three";

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired IdentityAdminService identity;
    @Autowired LimitRuleSnapshot ruleSnapshot;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;

    static String body(String model, String content) {
        return """
                {"id": "c", "object": "chat.completion", "created": 1700000000, "model": "%s",
                 "choices": [{"index": 0, "message": {"role": "assistant", "content": %s}, "finish_reason": "stop"}],
                 "usage": {"prompt_tokens": 5, "completion_tokens": 4, "total_tokens": 9}}
                """.formatted(model, com.fasterxml.jackson.databind.node.TextNode.valueOf(content).toString());
    }

    void answers(String cheap, String base) {
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(matchingJsonPath("$.model", equalTo("gpt-4o-mini")))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body("gpt-4o-mini", cheap))));
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).withRequestBody(matchingJsonPath("$.model", equalTo("gpt-4o")))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body("gpt-4o", base))));
    }

    int calls(String model) {
        return provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model)))).size();
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> admin(String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("sadmin", "pw").exchange("http://localhost:" + port + path, HttpMethod.POST,
                new HttpEntity<>(body, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> chat(String raw, String model) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(raw);
        Map<String, Object> b = new HashMap<>(Map.of("model", model, "max_tokens", 50,
                "messages", List.of(Map.of("role", "user", "content", "extract the invoice total " + UUID.randomUUID()))));
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST, new HttpEntity<>(b, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    static String code(ResponseEntity<Map> r) {
        return r.getBody() == null || !(r.getBody().get("error") instanceof Map e) ? null : (String) e.get("code");
    }

    @BeforeEach
    void policy() {
        if (PROMOTED.get()) {
            return;
        }
        users.deleteAll();
        users.save(new AdminAccount("sadmin", encoder.encode("pw"), Role.ADMIN));
        String cascadeEpoch = (String) admin("/admin/quality/epochs", QualityTestPolicies.spec("qs-safe", "json-fields:total"))
                .getBody().get("id");
        assertThat(admin("/admin/quality/epochs/" + cascadeEpoch + "/adjudicate", QualityTestPolicies.qualifyingBatch())
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        String plainEpoch = (String) admin("/admin/quality/epochs", QualityTestPolicies.spec("qs-guard", "none"))
                .getBody().get("id");
        assertThat(admin("/admin/quality/epochs/" + plainEpoch + "/adjudicate", QualityTestPolicies.qualifyingBatch())
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> promoted = admin("/admin/quality/policy/promote", Map.of("document", Map.of(
                "schema", "pointsman.quality-policy/v1",
                "expires_at", java.time.Instant.now().plus(java.time.Duration.ofDays(20)).toString(),
                "profiles", List.of(QualityTestPolicies.profile("qs-safe", "qsafe", cascadeEpoch),
                        QualityTestPolicies.profile("qs-guard", "qguard", plainEpoch))), "reason", "safety e2e"));
        assertThat(promoted.getStatusCode()).as(String.valueOf(promoted.getBody())).isEqualTo(HttpStatus.OK);
        PROMOTED.set(true);
    }

    String key(List<String> allowed) {
        Organization org = identity.createOrganization("safe-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        return identity.issueKey(new KeySpec("k", null, null, org.getId(), null, allowed, null, null, KeyKind.SERVICE, null))
                .rawKey();
    }

    // ── R1: an escalation is a destination like any other ─────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("rawtypes")
    void r1_aCallerAllowedTheQualifiedModelButNotTheBaselineNeverReachesTheBaseline() {
        String raw = key(List.of("gpt-4o-mini"));
        answers(PROSE, "{\"total\": 3}");
        ResponseEntity<Map> r = chat(raw, "qsafe");
        assertThat(calls("gpt-4o-mini")).isEqualTo(1);
        assertThat(calls("gpt-4o")).as("the forbidden baseline must receive ZERO calls").isZero();
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(code(r)).isEqualTo("quality_cascade_unverified");
        assertThat(String.valueOf(r.getBody())).contains("escalation_not_eligible").doesNotContain(PROSE);
    }

    @Test
    @SuppressWarnings("rawtypes")
    void r1_aPermittedEscalationStillServesAndIsTheOnlyExtraCall() {
        String raw = key(List.of());
        answers(PROSE, "{\"total\": 3}");
        ResponseEntity<Map> r = chat(raw, "qsafe");
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(r.getHeaders().getFirst("X-Quality-Cascade")).startsWith("escalated_accepted; stages=2");
        assertThat(calls("gpt-4o-mini")).isEqualTo(1);
        assertThat(calls("gpt-4o")).isEqualTo(1);
        // R2: the escalation went out with an explicit output cap: the one its cost bound was computed from
        assertThat(provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("gpt-4o")))
                .withRequestBody(matchingJsonPath("$.max_tokens", equalTo("50"))))).hasSize(1);
    }

    // ── R6: DEGRADE cannot carry a request out of its quality contract ────────────────────────────────────────────

    void degradeRule(String raw, UUID orgId, String target) {
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.nameUUIDFromBytes(("degrade-" + orgId).getBytes()), Derivation.orgScopeId(orgId), Map.of(), List.of(),
                dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new BigDecimal("1"),
                new dev.pointsman.gateway.core.limit.LimitWindow(dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                dev.pointsman.gateway.core.limit.LimitAction.DEGRADE, dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE,
                null, target)));
        ruleSnapshot.reload();
    }

    @Test
    @SuppressWarnings("rawtypes")
    void r6_aDegradeOutOfAQualityGroupIsRefusedBeforeAnyDispatch() {
        Organization org = identity.createOrganization("deg-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        String raw = identity.issueKey(new KeySpec("k", null, null, org.getId(), null, List.of(), null, null, KeyKind.SERVICE,
                null)).rawKey();
        degradeRule(raw, org.getId(), "gpt-4o-mini");
        answers("{\"total\": 3}", "{\"total\": 3}");
        assertThat(chat(raw, "qguard").getStatusCode()).isEqualTo(HttpStatus.OK);           // under the rule
        int before = calls("gpt-4o-mini") + calls("gpt-4o");
        ResponseEntity<Map> crossed = chat(raw, "qguard");                                  // crosses -> DEGRADE
        assertThat(calls("gpt-4o-mini") + calls("gpt-4o")).as("no dispatch for the refused request").isEqualTo(before);
        assertThat(crossed.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(code(crossed)).isEqualTo("quality_policy_unavailable");
        assertThat(String.valueOf(crossed.getBody())).contains("degrade_leaves_quality_contract");
        assertThat(crossed.getHeaders().getFirst("X-Cache")).isNull();                        // nothing replayed either
    }

    @Test
    @SuppressWarnings("rawtypes")
    void r6_aLegacyGroupStillDegradesAsBefore() {
        Organization org = identity.createOrganization("legacy-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        String raw = identity.issueKey(new KeySpec("k", null, null, org.getId(), null, List.of(), null, null, KeyKind.SERVICE,
                null)).rawKey();
        degradeRule(raw, org.getId(), "gpt-4o-mini");
        answers("{\"total\": 3}", "{\"total\": 3}");
        assertThat(chat(raw, "qlegacy").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> crossed = chat(raw, "qlegacy");
        assertThat(crossed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(crossed.getHeaders().getFirst("X-Degraded")).isEqualTo("qlegacy->gpt-4o-mini");
    }
}
