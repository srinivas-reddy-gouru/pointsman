package dev.pointsman.gateway.quality;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.WithSemanticCache;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.AdminAuditEventRepository;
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The quality lifecycle through the REAL application: admin API, Postgres-shaped entities (H2), key auth, the chat
 * endpoint, the router, the cache and the receipt. One scenario, in order, because the policy is global state.
 *
 * <p>Acceptance: AQ12, AQ14, AQ15, AQ17, AQ22, AQ30, AQ53, AQ54 (and the router-level AQs again, end to end).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=quality-e2e",
        "pointsman.auth.require-virtual-key=true",
        "pointsman.quality.enabled=true",
        "pointsman.routing.groups.qsupport.strategy=quality-guarded",
        "pointsman.routing.groups.qsupport.candidates[0].provider=openai",
        "pointsman.routing.groups.qsupport.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.qsupport.candidates[1].provider=openai",
        "pointsman.routing.groups.qsupport.candidates[1].model=gpt-4o",
        "pointsman.routing.groups.qplain.strategy=priority",
        "pointsman.routing.groups.qplain.candidates[0].provider=openai",
        "pointsman.routing.groups.qplain.candidates[0].model=gpt-4o-mini"})
@ActiveProfiles("test")
@WithSemanticCache
class QualityEndToEndTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    static final String ANSWER = """
            {"id": "c", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
             "choices": [{"index": 0, "message": {"role": "assistant", "content": "ok"}, "finish_reason": "stop"}],
             "usage": {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}}
            """;

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired IdentityAdminService identity;
    @Autowired QualityReceiptSeal seal;
    @Autowired JdbcTemplate jdbc;
    @Autowired AdminAuditEventRepository audits;

    @BeforeEach
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("qadmin", encoder.encode("pw"), Role.ADMIN));
        users.save(new AdminAccount("qviewer", encoder.encode("pw"), Role.VIEWER));
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(ANSWER)));
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    String url(String p) {
        return "http://localhost:" + port + p;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    ResponseEntity<Map> admin(String user, HttpMethod method, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth(user, "pw").exchange(url(path), method, new HttpEntity<>(body, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<List> adminList(String path) {
        return rest.withBasicAuth("qadmin", "pw").getForEntity(url(path), List.class);
    }

    record Key(UUID org, UUID id, String raw) {
    }

    Key key(String orgName) {
        Organization org = identity.createOrganization(orgName + "-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        var issued = identity.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null));
        return new Key(org.getId(), issued.key().getId(), issued.rawKey());
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> chat(Key k, String model, String prompt) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(k.raw());
        Map<String, Object> body = Map.of("model", model, "messages", List.of(Map.of("role", "user", "content", prompt)));
        return rest.exchange(url("/v1/chat/completions"), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> assess(Key k, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(k.raw());
        return rest.exchange(url("/v1/quality/assessments"), HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    static Map<String, Object> assessment(String receipt, String source, String external, long revision, String outcome) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("receipt", receipt);
        m.put("rubric_id", "fields");
        m.put("rubric_version", "3");
        m.put("outcome", outcome);
        m.put("source", source);
        m.put("external_id", external);
        m.put("revision", revision);
        return m;
    }

    static Map<String, Object> spec(double qMin) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("schema", dev.pointsman.gateway.quality.adjudication.EvaluationSpec.SCHEMA);
        s.put("profile_id", "qs");
        s.put("rubric", Map.of("id", "fields", "version", "3"));
        s.put("baseline", Map.of("model", "gpt-4o", "model_version", "2024-08-06"));
        s.put("candidates", List.of(Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18")));
        s.put("groups", List.of("all"));
        s.put("q_min", qMin);
        s.put("delta", 0.05);
        s.put("severe_max", 0.05);
        s.put("confidence", 0.95);
        s.put("method", "clopper-pearson-bonferroni-v1");
        s.put("design", "independent");
        s.put("evidence_ttl_days", 30);
        s.put("scope", Map.of("orgs", List.of()));
        s.put("pipeline", Map.of("task_source", "group_default", "task_types", List.of(), "baseline_fallbacks", List.of(),
                "cascade", "none"));
        s.put("illustrative", false);
        // the frozen cohort: 300 tasks, every model answers every task (the batch below is exactly this membership)
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 300; i++) tasks.add(Map.of("task_id", "t" + i, "group", "all"));
        s.put("manifest", Map.of("tasks", tasks));
        return s;
    }

    static Map<String, Object> batch(int cheapSuccess, int n) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o-mini", "model_version", "2024-07-18",
                    "outcome", i < cheapSuccess ? "success" : "failure", "severe", false));
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o", "model_version", "2024-08-06",
                    "outcome", i < n - 5 ? "success" : "failure", "severe", false));
        }
        return Map.of("schema", "pointsman.quality-eval-batch/v2", "rows", rows);
    }

    static Map<String, Object> draft(String epochId) {
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("id", "qs");
        profile.put("group", "qsupport");
        profile.put("default_for_group", true);
        profile.put("rubric", Map.of("id", "fields", "version", "3"));
        profile.put("baseline", "gpt-4o");
        profile.put("baseline_fallbacks", List.of());
        profile.put("orgs", List.of());
        profile.put("hints", Map.of("trust", "none", "task_types", List.of()));
        profile.put("pipeline", Map.of("task_source", "group_default"));
        profile.put("exploration", Map.of("epsilon", 0.0));
        profile.put("qualified", epochId == null ? List.of()
                : List.of(Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18", "epoch_id", epochId)));
        return Map.of("schema", "pointsman.quality-policy/v1",
                "expires_at", java.time.Instant.now().plus(java.time.Duration.ofDays(20)).toString(),
                "profiles", List.of(profile));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> withSelection(Map<String, Object> draft, String selection) {
        Map<String, Object> profile = new LinkedHashMap<>((Map<String, Object>) ((List<?>) draft.get("profiles")).get(0));
        profile.put("selection", selection);
        Map<String, Object> out = new LinkedHashMap<>(draft);
        out.put("profiles", List.of(profile));
        return out;
    }

    // ── the scenario ───────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void theLifecycleFromEvidenceToRoutingToReceipts() {
        // AQ54: a VIEWER is refused every quality operation by the handler itself.
        assertThat(admin("qviewer", HttpMethod.GET, "/admin/quality/status", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(admin("qviewer", HttpMethod.POST, "/admin/quality/epochs", spec(0.9)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(admin("qviewer", HttpMethod.POST, "/admin/quality/policy/promote",
                Map.of("document", draft(null), "reason", "x")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Key app = key("app");

        // AQ26 end to end: before any policy, the quality group refuses with the typed 503 - no provider call.
        int before = provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size();
        ResponseEntity<Map> refused = chat(app, "qsupport", "hello");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((Map) refused.getBody().get("error")).get("code")).isEqualTo("quality_policy_unavailable");
        assertThat(provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size()).isEqualTo(before);

        // Register and adjudicate one epoch: QUALIFIED.
        ResponseEntity<Map> epoch = admin("qadmin", HttpMethod.POST, "/admin/quality/epochs", spec(0.9));
        assertThat(epoch.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String epochId = (String) epoch.getBody().get("id");
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/epochs", spec(0.9)).getBody().get("id")).isEqualTo(epochId);
        // Gateway review (17 Oct 2026): the same corpus registered again BEFORE either is adjudicated - reordered - saw
        // no look at registration; it is the second look at promotion, whatever order they registered in.
        Map<String, Object> twin = spec(0.9);
        List<Map<String, Object>> reordered = new ArrayList<>((List<Map<String, Object>>) ((Map) twin.get("manifest")).get("tasks"));
        java.util.Collections.reverse(reordered);
        twin.put("manifest", Map.of("tasks", reordered));
        ResponseEntity<Map> twinEpoch = admin("qadmin", HttpMethod.POST, "/admin/quality/epochs", twin);
        assertThat(twinEpoch.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(twinEpoch.getBody().get("respecified_after_look")).isEqualTo(false);
        String twinId = (String) twinEpoch.getBody().get("id");
        ResponseEntity<Map> adjudicated = admin("qadmin", HttpMethod.POST, "/admin/quality/epochs/" + epochId + "/adjudicate", batch(300, 300));
        assertThat(adjudicated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/epochs/" + twinId + "/adjudicate", batch(300, 300))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        Map previewTwin = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", draft(twinId)).getBody();
        assertThat(previewTwin.get("valid")).isEqualTo(false);
        assertThat(previewTwin.get("errors").toString()).contains("repeated looks, counted at promotion");
        Map result = (Map) adjudicated.getBody().get("result");
        assertThat(((Map) ((Map) result.get("candidates")).get("gpt-4o-mini@2024-07-18")).get("verdict")).isEqualTo("QUALIFIED");
        // AQ22: one look per epoch; the second adjudication is refused and the first stays.
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/epochs/" + epochId + "/adjudicate", batch(300, 300))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        // AQ22: re-specifying the same corpus after a look is recorded and can never promote.
        ResponseEntity<Map> respec = admin("qadmin", HttpMethod.POST, "/admin/quality/epochs", spec(0.8));
        assertThat(respec.getBody().get("respecified_after_look")).isEqualTo(true);
        String respecId = (String) respec.getBody().get("id");
        admin("qadmin", HttpMethod.POST, "/admin/quality/epochs/" + respecId + "/adjudicate", batch(300, 300));
        Map previewRespec = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", draft(respecId)).getBody();
        assertThat(previewRespec.get("valid")).isEqualTo(false);
        assertThat(previewRespec.get("errors").toString()).contains("re-specified");

        // A draft cannot assert its own evidence bindings.
        Map<String, Object> forged = new LinkedHashMap<>(draft(epochId));
        Map<String, Object> p0 = new LinkedHashMap<>((Map<String, Object>) ((List) forged.get("profiles")).get(0));
        p0.put("qualified", List.of(Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18", "epoch_id", epochId,
                "registry_digest", "made-up")));
        forged.put("profiles", List.of(p0));
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", forged).getBody().get("errors").toString())
                .contains("bound by the server");

        // Preview, then promote v1.
        Map preview = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", draft(epochId)).getBody();
        assertThat(preview.get("valid")).isEqualTo(true);
        // selection: absent from a draft that does not declare it (the canonical bytes, and so every profile digest,
        // are what they were before the field existed); declared, it survives the server's re-binding; any other value
        // is refused.
        assertThat((Map) ((List) ((Map) preview.get("bound")).get("profiles")).get(0)).doesNotContainKey("selection");
        Map<String, Object> banditDraft = withSelection(draft(epochId), "bandit");
        Map banditPreview = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", banditDraft).getBody();
        assertThat(banditPreview.get("valid")).isEqualTo(true);
        assertThat(((Map) ((List) ((Map) banditPreview.get("bound")).get("profiles")).get(0)).get("selection"))
                .isEqualTo("bandit");
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview",
                withSelection(draft(epochId), "fastest")).getBody().get("errors").toString())
                .contains("selection must be cheapest, bandit or cost");
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview",
                withSelection(draft(epochId), "cost")).getBody().get("valid")).isEqualTo(true);
        Map<String, Object> floored = withSelection(draft(epochId), "cost");
        ((Map<String, Object>) ((List<?>) floored.get("profiles")).get(0)).put("feedback_floor", 0.8);
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", floored).getBody().get("valid"))
                .isEqualTo(true);
        Map<String, Object> misplaced = withSelection(draft(epochId), "cheapest");
        ((Map<String, Object>) ((List<?>) misplaced.get("profiles")).get(0)).put("feedback_floor", 0.8);
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/preview", misplaced).getBody()
                .get("errors").toString()).contains("feedback_floor applies only to selection cost");
        ResponseEntity<Map> v1 = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/promote",
                Map.of("document", draft(epochId), "reason", "first qualified model"));
        assertThat(v1.getStatusCode()).isEqualTo(HttpStatus.OK);
        long version1 = ((Number) v1.getBody().get("version")).longValue();
        // Optimistic concurrency: a promotion that does not name the active version is refused.
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/policy/promote",
                Map.of("document", draft(epochId), "reason", "stale")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // The qualified, cheaper model serves; the response says so and carries a receipt.
        ResponseEntity<Map> served = chat(app, "qsupport", "what is our refund policy?");
        assertThat(served.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(served.getHeaders().getFirst("X-Quality-Route")).startsWith("qualified; profile=qs; policy=" + version1);
        String receipt = served.getHeaders().getFirst("X-Quality-Receipt");
        assertThat(receipt).startsWith("q1.");
        // AQ30: the quality group bypasses the response cache - an identical request goes upstream again...
        int calls = provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size();
        ResponseEntity<Map> again = chat(app, "qsupport", "what is our refund policy?");
        assertThat(again.getHeaders().getFirst("X-Quality-Route")).startsWith("qualified");
        assertThat(provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size()).isEqualTo(calls + 1);
        // ...while the same prompt on a plain group IS cached (the control that makes the assertion above mean something).
        chat(app, "qplain", "control prompt for the cache");
        int plainCalls = provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size();
        ResponseEntity<Map> plainAgain = chat(app, "qplain", "control prompt for the cache");
        assertThat(plainAgain.getHeaders().getFirst("X-Cache")).startsWith("HIT");
        assertThat(provider.findAll(postRequestedFor(urlEqualTo("/v1/chat/completions"))).size()).isEqualTo(plainCalls);
        assertThat(plainAgain.getHeaders().getFirst("X-Quality-Route")).isNull();

        // Evidence with the receipt: the app key may only rate voluntarily (AQ12)...
        assertThat(assess(app, assessment(receipt, "trusted_validator", "e1", 0, "success")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> voluntary = assess(app, assessment(receipt, "voluntary", "v1", 0, "success"));
        assertThat(voluntary.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(voluntary.getBody().get("namespace")).isEqualTo("voluntary");
        assertThat(voluntary.getBody().get("served_model")).isEqualTo("gpt-4o-mini");
        // ...a registered validator may submit trusted evidence (registered by the org's administrator).
        var vIssued = identity.issueKey(new KeySpec("validator", null, null, app.org(), null, List.of(), null, KeyKind.SERVICE, null));
        Key v = new Key(app.org(), vIssued.key().getId(), vIssued.rawKey());
        assertThat(admin("qadmin", HttpMethod.POST, "/admin/quality/orgs/" + app.org() + "/validators",
                Map.of("key_id", v.id().toString(), "name", "fields-checker", "rubrics", List.of("fields")))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> trusted = assess(v, assessment(receipt, "trusted_validator", "job-1", 0, "failure"));
        assertThat(trusted.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String evidenceKey = (String) trusted.getBody().get("evidence_key");
        assertThat(assess(v, assessment(receipt, "trusted_validator", "job-1", 0, "failure")).getStatusCode())
                .isEqualTo(HttpStatus.OK);                                                       // duplicate
        assertThat(assess(v, assessment(receipt, "trusted_validator", "job-1", 0, "success")).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);                                                 // same revision, other payload
        assertThat(assess(v, assessment(receipt, "trusted_validator", "job-1", 1, "success")).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);                                                  // a correction
        // AQ12: another organization cannot use this receipt.
        Key other = key("other");
        ResponseEntity<Map> cross = assess(other, assessment(receipt, "voluntary", "x", 0, "failure"));
        assertThat(cross.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(((Map) cross.getBody().get("error")).get("code")).isEqualTo("receipt_not_for_this_organization");
        // AQ14: weights and counts are not accepted.
        Map<String, Object> weighted = assessment(receipt, "voluntary", "w", 0, "success");
        weighted.put("weight", 9);
        assertThat(assess(app, weighted).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // AQ17: an oversized evidence reference is refused, never truncated into storage.
        Map<String, Object> big = assessment(receipt, "voluntary", "b", 0, "success");
        big.put("evidence_ref", "r".repeat(10_000));
        assertThat(assess(app, big).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // AQ15: an expired receipt is refused.
        String old = seal.seal(new QualityReceipt("d-old", app.org(), "gpt-4o-mini", "qs", version1, "sk", "qualified",
                System.currentTimeMillis() - 200L * 3_600_000L)).orElseThrow();
        assertThat(assess(app, assessment(old, "voluntary", "o", 0, "success")).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // Counts: the correction stands (one success), one independent trusted label; voluntary separate.
        Map counts = admin("qadmin", HttpMethod.GET, "/admin/quality/orgs/" + app.org() + "/evidence/" + evidenceKey, null).getBody();
        assertThat(((Map) counts.get("trusted")).get("independent")).isEqualTo(1);
        assertThat(((Map) counts.get("trusted")).get("successes")).isEqualTo(1);

        // AQ54: rollback re-validates; evidence that has expired since is not revived.
        ResponseEntity<Map> v2 = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/promote",
                Map.of("document", draft(null), "expected_version", version1, "reason", "pause the cheaper model"));
        long version2 = ((Number) v2.getBody().get("version")).longValue();
        assertThat(chat(app, "qsupport", "after pause").getHeaders().getFirst("X-Quality-Route")).startsWith("baseline");
        jdbc.update("UPDATE quality_epochs SET adjudicated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(40))), UUID.fromString(epochId));
        ResponseEntity<Map> rollback = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/rollback",
                Map.of("target_version", version1, "expected_version", version2, "reason", "restore"));
        assertThat(rollback.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(rollback.getBody().toString()).contains("expired");
        ResponseEntity<Map> dropped = admin("qadmin", HttpMethod.POST, "/admin/quality/policy/rollback",
                Map.of("target_version", version1, "expected_version", version2, "drop_expired", true, "reason", "restore minus expired"));
        assertThat(dropped.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dropped.getBody().get("rollback_of")).isEqualTo((int) version1);
        // AQ53: status reports the baseline as unqualified and no qualified model - not green.
        Map status = admin("qadmin", HttpMethod.GET, "/admin/quality/status", null).getBody();
        Map profile = (Map) ((List) status.get("profiles")).get(0);
        assertThat(profile.get("qualified")).asList().isEmpty();
        assertThat(profile.get("baseline_evidence")).isEqualTo("baseline_unqualified");
        // 16 Oct 2026: the profile's selection mode and feedback floor are reported, the default written out
        assertThat(profile.get("selection")).isEqualTo("cheapest");
        assertThat((Map<String, Object>) profile).containsKey("feedback_floor");
        assertThat(profile.get("feedback_floor")).isNull();
        // and each epoch says whether its spec gates on latency (these specs declare none)
        Map epoch0 = (Map) ((List) adminList("/admin/quality/epochs").getBody()).get(0);
        assertThat((Map<String, Object>) epoch0).containsKey("latency_gate");
        assertThat(epoch0.get("latency_gate")).isNull();
        // Every version stays readable; every write is audited.
        assertThat(adminList("/admin/quality/policy/versions").getBody()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(audits.findAll()).anyMatch(a -> a.getAction().equals("quality.policy.promote"))
                .anyMatch(a -> a.getAction().equals("quality.policy.rollback"))
                .anyMatch(a -> a.getAction().equals("quality.epoch.adjudicate"));
    }
}
