package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.LogGuardrail;
import dev.pointsman.gateway.guardrail.rules.WebhookGuardrail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * GR-4 unit pins — deterministic fake transports throughout (the {@code ExternalCallTransport}
 * seam; no HTTP here — the wire-level pins live in {@code ExternalGuardrailApiTest}):
 * <ul>
 *   <li><b>M-VERDICT-BOTH-WAYS</b> — false blocks with OUR generic message, true passes.</li>
 *   <li><b>M-REASON-CAPPED-TO-AUDIT</b> — a hostile/oversized webhook reason lands length-capped in
 *       the audit detail and NEVER in the wire-facing Block message.</li>
 *   <li><b>M-MALFORMED-IS-COULDNT-RUN</b> — unparseable / verdict-less responses throw (the GR-1
 *       path), never a silent pass.</li>
 *   <li><b>M-CRED-SENTINEL (exception + degraded surfaces)</b> — the credential flows to the
 *       transport and appears in NO exception message (the other sentinel surfaces — logs, response
 *       headers/body, audit — are pinned at the API level).</li>
 *   <li><b>M-LOG-MONITOR-ONLY</b> — configured enforce is rejected to MONITOR (the loud-boot
 *       idiom); always-ALLOW on success; a transport failure propagates (→ monitor fail-open +
 *       degraded, GR-1/GR-2's already-pinned machinery).</li>
 * </ul>
 */
class ExternalGuardrailTest {

    private static ChatCompletionRequest req() {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "classify me")), 64, 0.0, false, "flex");
    }

    private static GuardrailContext input(ChatCompletionRequest r) {
        return new GuardrailContext(Stage.INPUT, r, null, "tenant-1");
    }

    private static WebhookGuardrail webhook(ExternalCallTransport transport) {
        return new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                true, "enforce", "https://hook.example/check", "Authorization", "SENTINEL-CRED-98765",
                500, false), transport);
    }

    // ── M-VERDICT-BOTH-WAYS + M-REASON-CAPPED-TO-AUDIT ───────────────────────

    @Test
    @DisplayName("verdict:false blocks with OUR generic message; the webhook's hostile reason goes capped to audit, never the wire")
    void falseVerdictBlocksGenericallyAndReasonIsCappedToAudit() {
        String hostile = "<script>alert(1)</script>" + "x".repeat(500);
        GuardrailAuditor auditor = mock(GuardrailAuditor.class);
        WebhookGuardrail rule = webhook((url, hn, hv, body, t) ->
                "{\"verdict\":false,\"data\":{\"message\":\"" + hostile.replace("\"", "") + "\"}}");
        rule.setGuardrailAuditor(auditor);

        GuardrailDecision d = rule.inspect(input(req()));

        assertThat(d).isInstanceOf(GuardrailDecision.Block.class);
        GuardrailDecision.Block block = (GuardrailDecision.Block) d;
        assertThat(block.message()).as("the wire message is OURS — external text is an injection surface")
                .isEqualTo("blocked by webhook guardrail webhook")
                .doesNotContain("script");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("tenant-1"), eq("webhook"), eq("input"), eq("webhook_reason"),
                any(), detail.capture());
        String audited = String.valueOf(detail.getValue().get("reason"));
        assertThat(audited.length()).as("capped, not verbatim").isLessThanOrEqualTo(200);
        assertThat(audited).as("the evidence IS there, just bounded").isNotEmpty();
    }

    @Test
    @DisplayName("verdict:true passes untouched")
    void trueVerdictPasses() {
        assertThat(webhook((url, hn, hv, body, t) -> "{\"verdict\":true}").inspect(input(req())))
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    // ── M-MALFORMED-IS-COULDNT-RUN ───────────────────────────────────────────

    @Test
    @DisplayName("malformed / verdict-less webhook responses throw into GR-1's path — never a silent pass")
    void malformedResponsesAreCouldntRun() {
        assertThatThrownBy(() -> webhook((u, hn, hv, b, t) -> "not json at all").inspect(input(req())))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> webhook((u, hn, hv, b, t) -> "{\"data\":{}}").inspect(input(req())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("verdict");
        assertThatThrownBy(() -> webhook((u, hn, hv, b, t) -> "{\"verdict\":\"yes\"}").inspect(input(req())))
                .as("a non-boolean verdict is malformed too").isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("an http:// URL without the dev flag is refused loudly (couldn't run safely)")
    void insecureSchemeRefusedWithoutTheFlag() {
        WebhookGuardrail rule = new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                true, "enforce", "http://hook.example/check", null, null, 500, false),
                (u, hn, hv, b, t) -> "{\"verdict\":true}");
        assertThatThrownBy(() -> rule.inspect(input(req())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("scheme");

        WebhookGuardrail devRule = new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                true, "enforce", "http://hook.example/check", null, null, 500, true),
                (u, hn, hv, b, t) -> "{\"verdict\":true}");
        assertThat(devRule.inspect(input(req()))).as("the explicit dev flag permits http")
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    // ── M-CRED-SENTINEL (the unit surfaces) ──────────────────────────────────

    @Test
    @DisplayName("the credential flows to the transport — and into NO exception message on any failure path")
    void credentialReachesTransportAndNoExceptionMessage() {
        AtomicReference<String> seenCred = new AtomicReference<>();
        WebhookGuardrail ok = webhook((url, hn, hv, body, t) -> {
            seenCred.set(hv);
            return "{\"verdict\":true}";
        });
        ok.inspect(input(req()));
        assertThat(seenCred.get()).as("the ONE place the credential goes").isEqualTo("SENTINEL-CRED-98765");

        WebhookGuardrail failing = webhook((url, hn, hv, body, t) -> {
            throw new IllegalStateException("external call failed: SocketTimeoutException");
        });
        assertThatThrownBy(() -> failing.inspect(input(req())))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(e -> assertThat(String.valueOf(e.getMessage()))
                        .as("class-name-only failure detail — never the credential")
                        .doesNotContain("SENTINEL-CRED-98765"));

        WebhookGuardrail malformed = webhook((url, hn, hv, body, t) -> "garbage");
        assertThatThrownBy(() -> malformed.inspect(input(req())))
                .satisfies(e -> assertThat(String.valueOf(e.getMessage()))
                        .doesNotContain("SENTINEL-CRED-98765")
                        .as("nor the response body").doesNotContain("garbage"));
    }

    // ── counted / uncounted transforms ───────────────────────────────────────

    @Test
    @DisplayName("a supplied count makes the Redact counted; without one, the UNKNOWN_COUNT degenerate G-B′ built for this producer")
    void transformCountsHonest() {
        var counted = (GuardrailDecision.Redact) webhook((u, hn, hv, b, t) -> """
                {"verdict":true,"data":{"count":4},
                 "transformed":{"messages":[{"role":"user","content":"x"}]}}""").inspect(input(req()));
        assertThat(counted.count()).isEqualTo(4);

        var uncounted = (GuardrailDecision.Redact) webhook((u, hn, hv, b, t) -> """
                {"verdict":true,"transformed":{"messages":[{"role":"user","content":"x"}]}}""").inspect(input(req()));
        assertThat(uncounted.count()).as("no fabricated number — disclosed as the bare rule name")
                .isEqualTo(GuardrailOutcome.UNKNOWN_COUNT);
    }

    // ── M-LOG-MONITOR-ONLY ───────────────────────────────────────────────────

    @Test
    @DisplayName("log: configured enforce is rejected to MONITOR; always-ALLOW on success; a transport failure propagates to the ruled fail-open")
    void logIsMonitorOnlyAndAlwaysAllows() {
        LogGuardrail enforceConfigured = new LogGuardrail(new LogGuardrail.LogProperties(
                true, "enforce", "https://sink.example/log", null, null, 500),
                (u, hn, hv, b, t) -> "ok");
        assertThat(enforceConfigured.mode()).as("MONITOR-only by contract — enforce is meaningless")
                .isEqualTo(GuardrailMode.MONITOR);
        assertThat(enforceConfigured.inspect(input(req()))).isEqualTo(GuardrailDecision.ALLOW);

        LogGuardrail failingSink = new LogGuardrail(new LogGuardrail.LogProperties(
                true, "monitor", "https://sink.example/log", null, null, 500),
                (u, hn, hv, b, t) -> { throw new IllegalStateException("external call failed: ConnectException"); });
        assertThatThrownBy(() -> failingSink.inspect(input(req())))
                .as("the throw lands in GR-1's MONITOR fail-open + the GR-2 degraded disclosure")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the payload carries stage/tenant/request — and response only at OUTPUT (the wire contract)")
    void payloadShapeMatchesTheContract() {
        AtomicReference<String> sent = new AtomicReference<>();
        ExternalCallTransport capture = (u, hn, hv, body, t) -> { sent.set(body); return "{\"verdict\":true}"; };

        webhook(capture).inspect(input(req()));
        assertThat(sent.get()).contains("\"stage\":\"input\"").contains("\"tenant\":\"tenant-1\"")
                .contains("classify me").doesNotContain("\"response\"");
    }

    /**
     * GR-7 (M-PCT): the shared latency timer PUBLISHES p50/p99 (Micrometer percentiles are
     * opt-in per timer) — the health page's headroom math needs the percentiles, not just
     * count/total. Mutation: drop {@code publishPercentiles} → the snapshot is empty → red.
     */
    @Test
    @DisplayName("the registry exposes p50/p99 for the external-latency timer after calls")
    void latencyTimerPublishesPercentiles() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        ExternalGuardrail rule = webhook((u, hn, hv, b, t) -> "{\"verdict\":true}");
        rule.setMeterRegistry(meters);   // package-private seam — upcast to the declaring type
        rule.inspect(input(req()));

        io.micrometer.core.instrument.Timer timer = meters
                .find("gateway.guardrail.external.duration").tag("name", "webhook").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.takeSnapshot().percentileValues())
                .as("p50 and p99 published — the headroom math's raw material")
                .extracting(io.micrometer.core.instrument.distribution.ValueAtPercentile::percentile)
                .containsExactlyInAnyOrder(0.5, 0.99);
    }
}
