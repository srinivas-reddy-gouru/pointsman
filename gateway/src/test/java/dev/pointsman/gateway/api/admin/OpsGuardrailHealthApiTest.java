package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.guardrail.GuardrailEvent;
import dev.pointsman.gateway.guardrail.GuardrailEventRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-7 — {@code GET /admin/ops/guardrails/health}. The load-bearing pins:
 * <ul>
 *   <li><b>M-WINDOW-BOTH-SIDES</b>: rows in the window are counted, rows outside are excluded —
 *       and widening the window (hours=720) brings the older row IN. Non-degraded actions (a
 *       block row) never enter the degradation counts. Mutation: drop the since filter → red.</li>
 *   <li><b>M-NEVER-SUMMED</b>: failed-open and failed-closed are separate fields at every level
 *       and NO field named a total exists anywhere on the wire — a summed "degradations: N" is
 *       the FE's sin to refuse, and the wire must not invite it. Mutation: add a total → red.</li>
 *   <li><b>M-ADMIN-GATED</b>: operator-global surface — TENANT_ADMIN and VIEWER get 403 (reject,
 *       not scope-down). Mutation: drop the gate → red.</li>
 *   <li><b>granularity server-computed</b>: ≤48h → 3h buckets, longer → daily; clamped to 720h.</li>
 *   <li><b>two-scopes honesty</b>: the wire labels counts cluster-wide and latency this-instance,
 *       and each latency row carries its live timeout budget.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=ops-guardrail-health")
@ActiveProfiles("test")
class OpsGuardrailHealthApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired GuardrailEventRepository events;

    @BeforeEach
    void seed() {
        events.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("tenant", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, UUID.randomUUID()));
        accounts.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));

        // pii, in-window: two failed-open (monitor) + one failed-closed (enforce)
        degraded("pii", "open", "monitor", Instant.now().minus(2, ChronoUnit.HOURS));
        degraded("pii", "open", "monitor", Instant.now().minus(5, ChronoUnit.HOURS));
        degraded("pii", "closed", "enforce", Instant.now().minus(2, ChronoUnit.HOURS));
        // pii, OUTSIDE the 24h window (29 days back — inside the 720h max window)
        degraded("pii", "open", "monitor", Instant.now().minus(29, ChronoUnit.DAYS));
        // webhook, in-window: the exercised risk acceptance
        degraded("webhook", "open", "override", Instant.now().minus(1, ChronoUnit.HOURS));
        // a BLOCK row in-window — a different incident class, never a degradation count
        events.save(new GuardrailEvent("t1", "pii", "input", "block", "enforce",
                Map.of("code", "pii.ssn")));

        // UX-1 activity seed — flags with multi-org attribution + a stage-split proof
        fired("pii", "flag", "input", "org-a", Instant.now().minus(3, ChronoUnit.HOURS));
        fired("pii", "flag", "input", "org-a", Instant.now().minus(4, ChronoUnit.HOURS));
        earliestFlag = Instant.now().minus(5, ChronoUnit.HOURS);
        fired("pii", "flag", "input", "org-b", earliestFlag);
        fired("pii", "flag", "input", "org-a", Instant.now().minus(29, ChronoUnit.DAYS));   // outside 24h
        fired("pii", "redact", "input", "org-a", Instant.now().minus(2, ChronoUnit.HOURS));
        fired("blocked-pattern", "block", "input", "org-a", Instant.now().minus(2, ChronoUnit.HOURS));
        fired("blocked-pattern", "block", "input", "org-b", Instant.now().minus(3, ChronoUnit.HOURS));
        fired("openai-moderation", "flag", "output", "org-a", Instant.now().minus(2, ChronoUnit.HOURS));
    }

    @Test
    void largeDegradationScanCrossesMetadataPagesAndBoundsTenantAttribution() {
        events.deleteAll();
        var at=Instant.now().minus(1,ChronoUnit.HOURS);
        for(int n=0;n<1001;n++) degraded("pii",n%2==0?"open":"closed","monitor",at);
        for(int n=0;n<50;n++) fired("pii","flag","input","org-"+String.format("%02d",n),at);
        var page=rest.withBasicAuth("admin","pw").getForObject("http://localhost:"+port+"/admin/ops/guardrails/health?hours=24",Map.class);
        Map rule=(Map)((List<?>)page.get("rules")).stream().filter(r->"pii".equals(((Map)r).get("name"))).findFirst().orElseThrow();
        Map counts=(Map)rule.get("degradations");
        assertThat(counts.get("failed_open")).isEqualTo(501);
        assertThat(counts.get("failed_closed")).isEqualTo(500);
        assertThat(events.flagCountsByRuleAndTenant(at.minusSeconds(1),List.of("pii"))).hasSize(3);
    }

    private Instant earliestFlag;

    private void degraded(String rule, String failed, String via, Instant at) {
        GuardrailEvent e = new GuardrailEvent("t1", rule, "input", "degraded",
                "monitor".equals(via) ? "monitor" : "enforce",
                Map.of("failed", failed, "via", via, "why", "IllegalStateException"));
        ReflectionTestUtils.setField(e, "occurredAt", at);
        events.save(e);
    }

    private void fired(String rule, String action, String stage, String tenant, Instant at) {
        GuardrailEvent e = new GuardrailEvent(tenant, rule, stage, action, "monitor", Map.of());
        ReflectionTestUtils.setField(e, "occurredAt", at);
        events.save(e);
    }

    // ── M-WINDOW-BOTH-SIDES ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-WINDOW-BOTH-SIDES: in-window counted split by failed/via; outside excluded; widening brings it in; a block row never enters")
    void countsAreWindowedBothSides() {
        Map<String, Object> pii = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "pii");
        Map<String, Object> deg = degradations(pii);
        assertThat(((Number) deg.get("failed_open")).longValue()).isEqualTo(2);
        assertThat(((Number) deg.get("failed_closed")).longValue()).isEqualTo(1);
        assertThat(((Number) deg.get("open_via_monitor")).longValue()).isEqualTo(2);
        assertThat(((Number) deg.get("open_via_override")).longValue()).isEqualTo(0);

        Map<String, Object> webhook = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "webhook");
        assertThat(((Number) degradations(webhook).get("open_via_override")).longValue())
                .as("the risk receipt's raw material").isEqualTo(1);

        // the buckets carry the same events, split by direction, never summed
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) pii.get("buckets");
        assertThat(buckets.stream().mapToLong(b -> ((Number) b.get("failed_open")).longValue()).sum()).isEqualTo(2);
        assertThat(buckets.stream().mapToLong(b -> ((Number) b.get("failed_closed")).longValue()).sum()).isEqualTo(1);

        // widening the window to the max brings the 29-day-old row IN (the filter is the window)
        Map<String, Object> wide = rule(get("admin", "/admin/ops/guardrails/health?hours=720"), "pii");
        assertThat(((Number) degradations(wide).get("failed_open")).longValue()).isEqualTo(3);

        // summary: the window totals, still split
        Map<String, Object> summary = summary(get("admin", "/admin/ops/guardrails/health?hours=24"));
        assertThat(((Number) summary.get("events_open")).longValue()).isEqualTo(3);
        assertThat(((Number) summary.get("events_closed")).longValue()).isEqualTo(1);
    }

    // ── M-NEVER-SUMMED ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-NEVER-SUMMED: no field named a total anywhere — the wire never invites the sum")
    void splitNeverPreSummedOnTheWire() {
        ResponseEntity<String> raw = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/ops/guardrails/health?hours=24"), String.class);
        assertThat(raw.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(raw.getBody()).contains("\"failed_open\"").contains("\"failed_closed\"");
        assertThat(raw.getBody().toLowerCase()).as("open and closed are never one number").doesNotContain("total");
    }

    // ── M-ADMIN-GATED ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-ADMIN-GATED: operator-global — TENANT_ADMIN and VIEWER are rejected, not scoped")
    void adminGated() {
        assertThat(rest.withBasicAuth("tenant", "pw")
                .getForEntity(url("/admin/ops/guardrails/health"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest.withBasicAuth("viewer", "pw")
                .getForEntity(url("/admin/ops/guardrails/health"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── granularity ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("bucket granularity is server-computed: ≤48h → 3h, longer → daily; window clamped to 720h")
    void bucketGranularityServerComputed() {
        Map<String, Object> day = get("admin", "/admin/ops/guardrails/health?hours=24").getBody();
        assertThat(day.get("bucket_hours")).isEqualTo(3);
        Map<String, Object> tenDays = get("admin", "/admin/ops/guardrails/health?hours=240").getBody();
        assertThat(tenDays.get("bucket_hours")).isEqualTo(24);
        Map<String, Object> clamped = get("admin", "/admin/ops/guardrails/health?hours=99999").getBody();
        assertThat(clamped.get("window_hours")).isEqualTo(720);
    }

    // ── two-scopes honesty + the live budget ─────────────────────────────────────────

    @Test
    @DisplayName("two scopes labeled at the wire: counts cluster-wide, latency this-instance — with the live timeout beside each external check")
    @SuppressWarnings("unchecked")
    void twoScopesLabeledAndLiveBudgetPresent() {
        Map<String, Object> body = get("admin", "/admin/ops/guardrails/health?hours=24").getBody();
        Map<String, Object> scopes = (Map<String, Object>) body.get("scopes");
        assertThat((String) scopes.get("counts")).contains("cluster-wide");
        assertThat((String) scopes.get("latency")).contains("this-instance");

        List<Map<String, Object>> latency = (List<Map<String, Object>>) body.get("latency");
        Map<String, Object> webhook = latency.stream()
                .filter(r -> "webhook".equals(r.get("name"))).findFirst().orElseThrow();
        assertThat(((Number) webhook.get("timeout_ms")).intValue())
                .as("the budget actually in force").isEqualTo(3000);
        assertThat(webhook.get("scope")).isEqualTo("instance");
        assertThat(webhook.get("p50_ms")).as("no calls on this instance yet → null, not 0").isNull();

        // per-rule state rides the existing control surface: webhook is external, pii (regex engine) is not
        Map<String, Object> whRule = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "webhook");
        assertThat(whRule.get("external")).isEqualTo(true);
        assertThat(whRule.get("fail_open_on_error")).isEqualTo(false);
        Map<String, Object> piiRule = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "pii");
        assertThat(piiRule.get("external")).isEqualTo(false);
        assertThat(piiRule).containsKeys("enabled", "mode", "stages");
    }

    // ── UX-1: activity + attribution + earliest-flag + conditional exactness ─────────

    @Test
    @DisplayName("UX-1: activity counts are windowed both-sides and split per action per stage — never merged")
    void activityCountsWindowedAndSplitByActionAndStage() {
        Map<String, Object> pii = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "pii");
        assertThat(count(pii, "flag", "input")).isEqualTo(3);
        assertThat(count(pii, "flag", "output")).isEqualTo(0);
        assertThat(count(pii, "redact", "input")).isEqualTo(1);
        assertThat(count(pii, "block", "input")).as("the pre-existing block row").isEqualTo(1);

        Map<String, Object> bp = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "blocked-pattern");
        assertThat(count(bp, "block", "input")).isEqualTo(2);
        assertThat(count(bp, "flag", "input")).as("blocks are never folded into flags").isEqualTo(0);

        Map<String, Object> om = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "openai-moderation");
        assertThat(count(om, "flag", "output")).isEqualTo(1);
        assertThat(count(om, "flag", "input")).as("stages are never merged").isEqualTo(0);

        // widening the window brings the 29-day-old flag IN
        Map<String, Object> wide = rule(get("admin", "/admin/ops/guardrails/health?hours=720"), "pii");
        assertThat(count(wide, "flag", "input")).isEqualTo(4);
    }

    @Test
    @DisplayName("UX-1 (rulings A+B): top-org attribution from rows; earliest flag in window; zero-flags → null and empty")
    @SuppressWarnings("unchecked")
    void attributionAndEarliestFlag() {
        Map<String, Object> pii = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "pii");
        List<Map<String, Object>> attribution = (List<Map<String, Object>>) pii.get("flag_attribution");
        assertThat(attribution).extracting(a -> a.get("tenant_id")).containsExactly("org-a", "org-b");
        assertThat(((Number) attribution.get(0).get("count")).longValue()).isEqualTo(2);
        assertThat(((Number) attribution.get(1).get("count")).longValue()).isEqualTo(1);

        assertThat(Instant.parse((String) pii.get("earliest_flag")).getEpochSecond())
                .as("ruling A: 'evidence since' = the earliest flag row in the window, never a state-age claim")
                .isEqualTo(earliestFlag.getEpochSecond());

        // zero flags (blocked-pattern has blocks, not flags): null date, empty attribution — no fabrication
        Map<String, Object> bp = rule(get("admin", "/admin/ops/guardrails/health?hours=24"), "blocked-pattern");
        assertThat(bp.get("earliest_flag")).isNull();
        assertThat((List<?>) bp.get("flag_attribution")).isEmpty();
    }

    @Test
    @DisplayName("UX-1: order rides the rule row; exactness is conditional and true at rate 1.0")
    void orderAndConditionalExactness() {
        ResponseEntity<Map<String, Object>> res = get("admin", "/admin/ops/guardrails/health?hours=24");
        Map<String, Object> om = rule(res, "openai-moderation");
        assertThat(om.get("order")).isEqualTo(510);

        assertThat(((Number) res.getBody().get("audit_sample_rate")).doubleValue()).isEqualTo(1.0);
        assertThat(res.getBody().get("exact")).as("rate 1.0 → the counts really are exact").isEqualTo(true);
    }

    @SuppressWarnings("unchecked")
    private static long count(Map<String, Object> rule, String action, String stage) {
        Map<String, Object> activity = (Map<String, Object>) rule.get("activity");
        Map<String, Object> byStage = (Map<String, Object>) activity.get(action);
        return ((Number) byStage.get(stage)).longValue();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(url(path), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rule(ResponseEntity<Map<String, Object>> r, String name) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) r.getBody().get("rules");
        return rules.stream().filter(m -> name.equals(m.get("name"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> degradations(Map<String, Object> rule) {
        return (Map<String, Object>) rule.get("degradations");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(ResponseEntity<Map<String, Object>> r) {
        return (Map<String, Object>) r.getBody().get("summary");
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
