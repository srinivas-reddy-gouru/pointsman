package dev.pointsman.gateway.quality;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.audit.QualityAuditJob;
import dev.pointsman.gateway.quality.audit.QualityAuditJobRepository;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/** The audit lane through the real application (AQ24, AQ36, AQ39, AQ42, AQ44). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=quality-audit-e2e",
        "pointsman.auth.require-virtual-key=true",
        "pointsman.quality.enabled=true",
        "pointsman.quality.audit.enabled=true",
        "pointsman.quality.audit.sample-rate=1.0",
        "pointsman.quality.aux.enabled=true",
        "pointsman.quality.aux.account-id=ops-eval",
        "pointsman.quality.aux.max-calls=100",
        "pointsman.quality.aux.max-spend-micros=1000000",
        "pointsman.quality.aux.max-unknown-micros=1000000",
        "pointsman.quality.aux.max-concurrent=4",
        "pointsman.quality.aux.max-attempt-micros=1000000",
        // the judge row is priced, so each judge call reserves its own bound (review 07, R2)
        "pointsman.pricing.models.judge-model.input-per-1k=0.001",
        "pointsman.pricing.models.judge-model.output-per-1k=0.002",
        // the test-only judge provider is declared bounded, as an operator would declare a supported adapter (C5)
        "pointsman.quality.aux.bounded-adapters=openai,openai_compatible,judgeprov",
        "pointsman.quality.judge.enabled=true",
        "pointsman.quality.judge.provider=judgeprov",
        "pointsman.quality.judge.model=judge-model",
        "pointsman.quality.judge.payload-consent=true",
        "pointsman.routing.groups.qaudit.strategy=quality-guarded",
        "pointsman.routing.groups.qaudit.candidates[0].provider=openai",
        "pointsman.routing.groups.qaudit.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.qaudit.candidates[1].provider=openai",
        "pointsman.routing.groups.qaudit.candidates[1].model=gpt-4o"})
@ActiveProfiles("test")
@Import(QualityAuditEndToEndTest.JudgeProviderConfig.class)
class QualityAuditEndToEndTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    static final AtomicInteger JUDGE_CALLS = new AtomicInteger();
    static volatile String lastJudgeUserTurn;

    /** A test-only provider standing in for the operator's judge: no network, a fixed strict verdict. */
    @TestConfiguration
    static class JudgeProviderConfig {
        @Bean
        LlmProvider judgeProvider() {
            return new LlmProvider() {
                @Override public String name() { return "judgeprov"; }
                @Override public boolean supports(String model) { return "judge-model".equals(model); }
                @Override public ChatCompletionResponse complete(ChatCompletionRequest request) {
                    JUDGE_CALLS.incrementAndGet();
                    lastJudgeUserTurn = request.messages().get(1).content();
                    return new ChatCompletionResponse("j", "chat.completion", 0L, "judge-model",
                            List.of(new ChatChoice(0, new ChatMessage("assistant", "{\"verdict\":\"fail\",\"severe\":false}"), "stop")),
                            new Usage(40, 6, 46));
                }
                @Override public Flux<ChatChunk> stream(ChatCompletionRequest request) {
                    return Flux.error(new UnsupportedOperationException());
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired IdentityAdminService identity;
    @Autowired QualityAuditJobRepository jobs;
    @Autowired QualityEventRepository events;

    @SuppressWarnings({"rawtypes"})
    ResponseEntity<Map> admin(HttpMethod method, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("qa-admin", "pw").exchange("http://localhost:" + port + path, method,
                new HttpEntity<>(body, h), Map.class);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aServedResponseIsSelectedJudgedAsProxyAccountedToTheOperatorAndItsMissingTrustedLabelShows() throws Exception {
        users.deleteAll();
        users.save(new AdminAccount("qa-admin", encoder.encode("pw"), Role.ADMIN));
        provider.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion","created":1700000000,"model":"gpt-4o",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"the refund window is 30 days"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":5,"completion_tokens":7,"total_tokens":12}}""")));
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("id", "qa");
        profile.put("group", "qaudit");
        profile.put("default_for_group", true);
        profile.put("rubric", Map.of("id", "refunds", "version", "1"));
        profile.put("baseline", "gpt-4o");
        profile.put("qualified", List.of());
        Map<String, Object> doc = Map.of("schema", "pointsman.quality-policy/v1",
                "expires_at", Instant.now().plusSeconds(86_400).toString(), "profiles", List.of(profile));
        assertThat(admin(HttpMethod.POST, "/admin/quality/policy/promote", Map.of("document", doc, "reason", "audit test"))
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        Organization org = identity.createOrganization("audit-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        String raw = identity.issueKey(new KeySpec("app", null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
        Instant from = Instant.now().minusSeconds(1);
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(raw);
        ResponseEntity<Map> served = rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(Map.of("model", "qaudit", "messages", List.of(
                        Map.of("role", "system", "content", "TENANT-SECRET system prompt"),
                        Map.of("role", "user", "content", "how long is the refund window?"))), h), Map.class);
        assertThat(served.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(served.getHeaders().getFirst("X-Quality-Route")).startsWith("baseline");
        assertThat(served.getHeaders().getFirst("X-Quality-Audit")).isEqualTo("selected; lane=audit; p=1.0");

        // The worker, off the request path, runs the judge and finishes the job.
        QualityAuditJob job = null;
        for (int i = 0; i < 100 && (job == null || job.getStatus() == QualityAuditJob.Status.SELECTED
                || job.getStatus() == QualityAuditJob.Status.ADMITTED); i++) {
            Thread.sleep(100);
            job = jobs.findAll().stream().findFirst().orElse(null);
        }
        assertThat(job).isNotNull();
        assertThat(job.getStatus()).isEqualTo(QualityAuditJob.Status.COMPLETED);
        assertThat(job.getInclusionProbability()).isEqualTo(1.0);
        assertThat(JUDGE_CALLS.get()).isEqualTo(1);
        assertThat(lastJudgeUserTurn).contains("refund window").doesNotContain("TENANT-SECRET");
        // The verdict exists ONLY as proxy evidence.
        var recorded = events.findByOrgIdAndDecisionIdOrderByIdAsc(org.getId(), job.getDecisionId());
        assertThat(recorded).hasSize(1);
        assertThat(recorded.get(0).getSource()).isEqualTo(QualitySource.JUDGE_PROXY);
        // AQ44: the judge call is on the operator account. Since review 07 (R2) it reserved its OWN bound (the judge
        // request as sent, its 64-token cap, the judge row's prices) and settled at its observed cost:
        // (40 x $0.001 + 6 x $0.002) / 1k = 52 micro-USD. Nothing is left as unknown exposure.
        Map aux = admin(HttpMethod.GET, "/admin/quality/auxiliary", null).getBody();
        assertThat(aux.get("calls_used")).isEqualTo(1);
        assertThat(aux.get("spent_micros")).isEqualTo(52);
        assertThat(aux.get("unknown_exposure_micros")).isEqualTo(0);
        assertThat(aux.get("fenced")).isEqualTo(false);
        assertThat(aux.get("billing_owner")).isEqualTo("operator");
        Long reserved = jdbc.queryForObject("SELECT reserved_micros FROM quality_aux_attempts WHERE kind = 'JUDGE'", Long.class);
        assertThat(reserved).as("the judge reserved a real bound, above what it then cost").isGreaterThan(52L);

        // ── R5 (review 07): windows are PREREGISTERED frames, sealed only against the identity that was evaluated ──
        Organization outsider = identity.createOrganization("audit-out-" + UUID.randomUUID(), IdentityAdminService.LimitSpec.NONE);
        String rawOut = identity.issueKey(new KeySpec("app", null, null, outsider.getId(), null, List.of(), null,
                KeyKind.SERVICE, null)).rawKey();
        // A window registered after it opened is refused: its outcomes may already have been seen.
        assertThat(admin(HttpMethod.POST, "/admin/quality/epochs", windowSpec(org, Instant.now().minusSeconds(5),
                Instant.now().plusSeconds(5))).getBody().toString()).contains("window_already_open");

        // Window A: one in-scope and one out-of-scope selection; the out-of-scope one is outside the preregistered frame.
        Instant aFrom = Instant.now().plusSeconds(2);
        Instant aTo = aFrom.plusSeconds(3);
        String epochA = (String) admin(HttpMethod.POST, "/admin/quality/epochs", windowSpec(org, aFrom, aTo)).getBody().get("id");
        sleepUntil(aFrom.plusMillis(100));
        serve(raw);
        serve(rawOut);
        sleepUntil(aTo.plusMillis(200));
        awaitFinished(2);
        ResponseEntity<Map> sealed = admin(HttpMethod.POST, "/admin/quality/epochs/" + epochA + "/seal-audit-window",
                Map.of("from", aFrom.toString(), "to", aTo.toString()));
        assertThat(sealed.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map result = (Map) sealed.getBody().get("result");
        Map baseline = (Map) ((Map) result.get("baseline")).get("all");
        assertThat(baseline.get("missing")).isEqualTo(1);           // the in-scope selection only; no trusted label
        assertThat(baseline.get("n")).isEqualTo(0);
        assertThat(((Map) ((Map) result.get("candidates")).get("gpt-4o-mini@v1")).get("verdict")).isEqualTo("INCOMPLETE");
        assertThat(audits.findAll()).anyMatch(a -> a.getAction().equals("quality.epoch.seal_audit_window")
                && String.valueOf(a.getDetail()).contains("excluded_out_of_scope=1"));

        // Window B: the alias served an identity other than the evaluated one -> refused, never relabelled; then a
        // different served pipeline -> refused; restored -> sealed. Nothing is credited to the wrong identity.
        Instant bFrom = Instant.now().plusSeconds(2);
        Instant bTo = bFrom.plusSeconds(3);
        String epochB = (String) admin(HttpMethod.POST, "/admin/quality/epochs", windowSpec(org, bFrom, bTo)).getBody().get("id");
        sleepUntil(bFrom.plusMillis(100));
        serve(raw);
        sleepUntil(bTo.plusMillis(200));
        awaitFinished(3);
        QualityAuditJob inB = jobs.findAll().stream().filter(j -> !j.getSelectedAt().isBefore(bFrom)).findFirst().orElseThrow();
        assertThat(inB.getServedRegistryDigest()).isNotNull();
        assertThat(inB.getServingPipeline()).isNotNull();
        jdbc.update("UPDATE quality_audit_jobs SET served_registry_digest = 'another-upstream' WHERE id = ?", inB.getId());
        assertThat(seal(epochB, bFrom, bTo).getBody().toString()).contains("served_identity_mismatch");
        jdbc.update("UPDATE quality_audit_jobs SET served_registry_digest = ?, serving_pipeline = 'another-pipeline' "
                + "WHERE id = ?", inB.getServedRegistryDigest(), inB.getId());
        assertThat(seal(epochB, bFrom, bTo).getBody().toString()).contains("served_pipeline_mismatch");
        jdbc.update("UPDATE quality_audit_jobs SET serving_pipeline = ? WHERE id = ?", inB.getServingPipeline(), inB.getId());
        assertThat(seal(epochB, bFrom, bTo).getStatusCode()).isEqualTo(HttpStatus.OK);
        // A different window than the registered one is refused.
        assertThat(seal(epochA, aFrom.minusSeconds(60), aTo).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.tenancy.AdminAuditEventRepository audits;

    @SuppressWarnings("rawtypes")
    ResponseEntity<Map> seal(String epoch, Instant from, Instant to) {
        return admin(HttpMethod.POST, "/admin/quality/epochs/" + epoch + "/seal-audit-window",
                Map.of("from", from.toString(), "to", to.toString()));
    }

    void serve(String rawKey) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(rawKey);
        assertThat(rest.exchange("http://localhost:" + port + "/v1/chat/completions", HttpMethod.POST,
                new HttpEntity<>(Map.of("model", "qaudit", "messages", List.of(Map.of("role", "user",
                        "content", "how long is the refund window? " + UUID.randomUUID()))), h), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    void awaitFinished(int atLeast) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            List<QualityAuditJob> all = jobs.findAll();
            if (all.size() >= atLeast + 1 && all.stream().noneMatch(j -> j.getStatus() == QualityAuditJob.Status.SELECTED
                    || j.getStatus() == QualityAuditJob.Status.ADMITTED)) {
                return;
            }
            Thread.sleep(100);
        }
    }

    static void sleepUntil(Instant t) throws InterruptedException {
        long ms = t.toEpochMilli() - System.currentTimeMillis();
        if (ms > 0) Thread.sleep(ms);
    }

    static Map<String, Object> windowSpec(Organization org, Instant from, Instant to) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("schema", dev.pointsman.gateway.quality.adjudication.EvaluationSpec.SCHEMA);
        spec.put("profile_id", "qa");
        spec.put("rubric", Map.of("id", "refunds", "version", "1"));
        spec.put("baseline", Map.of("model", "gpt-4o", "model_version", "v1"));
        spec.put("candidates", List.of(Map.of("model", "gpt-4o-mini", "model_version", "v1")));
        spec.put("groups", List.of("all"));
        spec.put("q_min", 0.9);
        spec.put("delta", 0.05);
        spec.put("severe_max", 0.05);
        spec.put("confidence", 0.95);
        spec.put("method", "clopper-pearson-bonferroni-v1");
        spec.put("design", "independent");
        spec.put("evidence_ttl_days", 30);
        spec.put("scope", Map.of("orgs", List.of(org.getId().toString())));
        spec.put("pipeline", Map.of("task_source", "group_default", "task_types", List.of(), "baseline_fallbacks",
                List.of(), "cascade", "none"));
        spec.put("illustrative", true);
        spec.put("audit_window", Map.of("from", from.toString(), "to", to.toString()));
        return spec;
    }
}
