package dev.pointsman.gateway.quality;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.identity.Organization;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The bounded cascade through the REAL application (S7; AQ49-AQ52 end to end): the controller holds the routed answer,
 * the verifier decides, the escalation is reserved on the operator account and the tenant ledger carries the primary
 * stage only. The provider answers per model, so the test controls which stage passes. One scenario, in order, because
 * the operator account's call cap is global state (max-calls=2 makes the third escalation unfunded).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=quality-cascade-e2e",
        "pointsman.auth.require-virtual-key=true",
        "pointsman.quality.enabled=true",
        "pointsman.quality.aux.enabled=true",
        "pointsman.quality.aux.account-id=ops-eval",
        "pointsman.quality.aux.max-calls=2",
        "pointsman.quality.aux.max-spend-micros=1000000",
        "pointsman.quality.aux.max-unknown-micros=1000000",
        "pointsman.quality.aux.max-concurrent=4",
        "pointsman.quality.aux.max-attempt-micros=1000000",
        "pointsman.quality.cascade.enabled=true",
        "pointsman.quality.cascade.groups=qcascade",
        "pointsman.quality.cascade.verifier=json-fields:total",
        "pointsman.quality.cascade.max-stage-micros=1000000",
        "pointsman.routing.groups.qcascade.strategy=quality-guarded",
        "pointsman.routing.groups.qcascade.candidates[0].provider=openai",
        "pointsman.routing.groups.qcascade.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.qcascade.candidates[1].provider=openai",
        "pointsman.routing.groups.qcascade.candidates[1].model=gpt-4o"})
@ActiveProfiles("test")
class QualityCascadeEndToEndTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    static final String PROSE_SECRET = "the total is probably three";

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired IdentityAdminService identity;
    @Autowired JdbcTemplate jdbc;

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

    @BeforeEach
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("cadmin", encoder.encode("pw"), Role.ADMIN));
    }

    String url(String p) {
        return "http://localhost:" + port + p;
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> admin(String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("cadmin", "pw").exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> chat(String raw, Map<String, Object> extra) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(raw);
        Map<String, Object> b = new HashMap<>(Map.of("model", "qcascade", "max_tokens", 50,
                "messages", List.of(Map.of("role", "user", "content", "extract the invoice total"))));
        b.putAll(extra);
        return rest.exchange(url("/v1/chat/completions"), HttpMethod.POST, new HttpEntity<>(b, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    static String code(ResponseEntity<Map> r) {
        return (String) ((Map) r.getBody().get("error")).get("code");
    }

    void qualifyTheCheapModel() {
        Map<String, Object> spec = new HashMap<>();
        spec.put("schema", dev.pointsman.gateway.quality.adjudication.EvaluationSpec.SCHEMA);
        spec.put("profile_id", "qc");
        spec.put("rubric", Map.of("id", "fields", "version", "1"));
        spec.put("baseline", Map.of("model", "gpt-4o", "model_version", "2024-08-06"));
        spec.put("candidates", List.of(Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18")));
        spec.put("groups", List.of("all"));
        spec.put("q_min", 0.9);
        spec.put("delta", 0.05);
        spec.put("severe_max", 0.05);
        spec.put("confidence", 0.95);
        spec.put("method", "clopper-pearson-bonferroni-v1");
        spec.put("design", "independent");
        spec.put("evidence_ttl_days", 30);
        spec.put("scope", Map.of("orgs", List.of()));
        // a cascade group: the evaluated pipeline includes the verifier the answers passed (review 07, R4)
        spec.put("pipeline", Map.of("task_source", "group_default", "task_types", List.of(), "baseline_fallbacks",
                List.of(), "cascade", "json-fields:total"));
        spec.put("illustrative", false);
        List<Map<String, Object>> tasks = new java.util.ArrayList<>();
        for (int i = 0; i < 300; i++) tasks.add(Map.of("task_id", "t" + i, "group", "all"));
        spec.put("manifest", Map.of("tasks", tasks));
        String epochId = (String) admin("/admin/quality/epochs", spec).getBody().get("id");
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 300; i++) {
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o-mini", "model_version", "2024-07-18",
                    "outcome", "success", "severe", false));
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o", "model_version", "2024-08-06",
                    "outcome", i < 295 ? "success" : "failure", "severe", false));
        }
        assertThat(admin("/admin/quality/epochs/" + epochId + "/adjudicate", Map.of("schema", "pointsman.quality-eval-batch/v2",
                "rows", rows)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> profile = new HashMap<>();
        profile.put("id", "qc");
        profile.put("group", "qcascade");
        profile.put("default_for_group", true);
        profile.put("rubric", Map.of("id", "fields", "version", "1"));
        profile.put("baseline", "gpt-4o");
        profile.put("baseline_fallbacks", List.of());
        profile.put("orgs", List.of());
        profile.put("hints", Map.of("trust", "none", "task_types", List.of()));
        profile.put("pipeline", Map.of("task_source", "group_default"));
        profile.put("exploration", Map.of("epsilon", 0.0));
        profile.put("qualified", List.of(Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18", "epoch_id", epochId)));
        assertThat(admin("/admin/quality/policy/promote", Map.of("document", Map.of("schema", "pointsman.quality-policy/v1",
                "expires_at", java.time.Instant.now().plus(java.time.Duration.ofDays(20)).toString(),
                "profiles", List.of(profile)), "reason", "cascade e2e")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("rawtypes")
    void theCascadeReleasesOnlyVerifiedAnswersAndAccountsForEveryStage() {
        Organization org = identity.createOrganization("casc-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        var issued = identity.issueKey(new KeySpec("casc", null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null));
        String raw = issued.rawKey();
        UUID keyId = issued.key().getId();
        qualifyTheCheapModel();

        // AQ51: a stream and a tool request are refused at the door - no provider call, nothing on either ledger.
        answers("{\"total\": 3}", "{\"total\": 3}");
        ResponseEntity<Map> stream = chat(raw, Map.of("stream", true));
        assertThat(stream.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(stream)).isEqualTo("quality_cascade_unsupported");
        // These test rows declare no tool capability, so admission refuses a tool request even earlier
        // (no_capable_model_allowed); the cascade's own tool refusal is pinned in QualityCascadeTest. Either way: 400,
        // no provider call.
        ResponseEntity<Map> tools = chat(raw, Map.of("tools", List.of(Map.of("type", "function",
                "function", Map.of("name", "f", "parameters", Map.of("type", "object"))))));
        assertThat(tools.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(calls("gpt-4o-mini") + calls("gpt-4o")).isZero();

        // AQ49: an accepted primary is served as is, one stage, no operator spend.
        ResponseEntity<Map> accepted = chat(raw, Map.of());
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getHeaders().getFirst("X-Quality-Cascade")).isEqualTo("primary_accepted; stages=1; check=format");
        assertThat(accepted.getHeaders().getFirst("X-Quality-Route")).startsWith("qualified; profile=qc");
        assertThat(calls("gpt-4o-mini")).isEqualTo(1);
        assertThat(calls("gpt-4o")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM quality_aux_attempts", Integer.class)).isZero();

        // AQ49: a rejected primary escalates once; the escalated answer is served and disclosed as the baseline; the
        // escalation is on the operator account, correlated; the tenant's ledger carries the primary stage only.
        answers(PROSE_SECRET, "{\"total\": 3}");
        ResponseEntity<Map> escalated = chat(raw, Map.of());
        assertThat(escalated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(escalated.getHeaders().getFirst("X-Quality-Cascade")).isEqualTo("escalated_accepted; stages=2; check=format");
        assertThat(escalated.getHeaders().getFirst("X-Quality-Route")).startsWith("baseline; profile=qc");
        assertThat(escalated.getBody().toString()).doesNotContain(PROSE_SECRET);
        assertThat(calls("gpt-4o-mini")).isEqualTo(1);
        assertThat(calls("gpt-4o")).isEqualTo(1);
        Map<String, Object> attempt = jdbc.queryForMap("SELECT kind, state, actual_micros, correlation FROM quality_aux_attempts");
        assertThat(attempt.get("kind")).isEqualTo("CASCADE");
        assertThat(attempt.get("state")).isEqualTo("SETTLED");
        assertThat(attempt.get("correlation")).isNotEqualTo("none");
        // The two door refusals wrote failure rows with no cost; every BILLED row is the primary stage's model.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM usage_events WHERE api_key_id = ? AND cost_usd > 0 "
                + "AND (model IS NULL OR model <> 'gpt-4o-mini')", Integer.class, keyId)).isZero();
        assertThat(jdbc.queryForList("SELECT model FROM usage_events WHERE api_key_id = ? AND cost_usd > 0 ORDER BY id",
                String.class, keyId)).containsExactly("gpt-4o-mini", "gpt-4o-mini");

        // AQ49 + AQ50: the final model is wrong too - a typed refusal, NEITHER answer released, both stages accounted.
        answers(PROSE_SECRET, PROSE_SECRET + " (base)");
        ResponseEntity<Map> refused = chat(raw, Map.of());
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(code(refused)).isEqualTo("quality_cascade_unverified");
        assertThat(refused.getBody().toString()).contains("final_rejected").doesNotContain(PROSE_SECRET);
        assertThat(calls("gpt-4o-mini") + calls("gpt-4o")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM quality_aux_attempts WHERE state = 'SETTLED'", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT model FROM usage_events WHERE api_key_id = ? AND cost_usd > 0 ORDER BY id",
                String.class, keyId)).containsExactly("gpt-4o-mini", "gpt-4o-mini", "gpt-4o-mini");   // the refused primary still settled

        // R7: a released answer passed a FORMAT check - it is never quality evidence: no event was written for any
        // of the releases above, so no success count moved.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM quality_events", Integer.class)).isZero();

        // AQ50: the operator account is exhausted (max-calls=2): no escalation runs, nothing is released.
        answers(PROSE_SECRET, "{\"total\": 3}");
        ResponseEntity<Map> unfunded = chat(raw, Map.of());
        assertThat(unfunded.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(unfunded.getBody().toString()).contains("escalation_unfunded").doesNotContain(PROSE_SECRET);
        assertThat(calls("gpt-4o")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM quality_aux_attempts", Integer.class)).isEqualTo(2);
    }
}
