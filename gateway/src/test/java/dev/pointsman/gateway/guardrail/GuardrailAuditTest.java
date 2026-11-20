package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The guardrail evidence trail: block / applied-redaction / monitor-flag each produce the expected
 * row through the REAL {@code GuardrailService} decision points; rows never carry matched content;
 * sampling is honored; and a failing recorder never affects the guardrail decision (a block still
 * blocks). Deterministic random seam — no statistics.
 */
class GuardrailAuditTest {

    private static final String PII_TEXT = "my ssn is 123-45-6789 thanks";

    private final GuardrailEventRecorder recorder = mock(GuardrailEventRecorder.class);

    private GuardrailAuditor auditor(double rate, double nextRandom) {
        return new GuardrailAuditor(rate, recorder, () -> nextRandom);
    }

    private static ChatCompletionRequest request(String content) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", content, null)), null, null, false);
    }

    /** A minimal guardrail returning a fixed decision, so the service's choke points drive the trail. */
    private static Guardrail fixed(String name, GuardrailMode mode, GuardrailDecision decision) {
        return new Guardrail() {
            @Override public String name() { return name; }
            @Override public boolean enabled() { return true; }
            @Override public GuardrailMode mode() { return mode; }
            @Override public java.util.Set<Stage> stages() { return java.util.Set.of(Stage.INPUT); }
            @Override public int order() { return 10; }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) { return decision; }
        };
    }

    private GuardrailService service(GuardrailAuditor auditor, Guardrail g) {
        return new GuardrailService(List.of(g), new SimpleMeterRegistry(), auditor,
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), true, false);
    }

    @Test
    void anEnforcedBlockRecordsTheRowBeforeThrowingAndNeverTheContent() {
        Guardrail g = fixed("secrets", GuardrailMode.ENFORCE,
                new GuardrailDecision.Block("secret.aws_key", "request blocked by secrets guardrail"));
        GuardrailService service = service(auditor(1.0, 0.0), g);

        assertThatThrownBy(() -> service.applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE))
                .isInstanceOf(GuardrailViolationException.class);

        ArgumentCaptor<GuardrailEvent> captor = ArgumentCaptor.forClass(GuardrailEvent.class);
        verify(recorder).record(captor.capture());
        GuardrailEvent e = captor.getValue();
        assertThat(e.getTenantId()).isEqualTo("org-1");
        assertThat(e.getGuardrailName()).isEqualTo("secrets");
        assertThat(e.getStage()).isEqualTo("input");
        assertThat(e.getAction()).isEqualTo("block");
        assertThat(e.getMode()).isEqualTo("enforce");
        assertThat(e.getDetail()).containsEntry("code", "secret.aws_key");
        // The PII-honeypot rule: no field of the row may carry the offending content.
        assertThat(e.getDetail().toString()).doesNotContain("123-45-6789");
    }

    @Test
    void anAppliedRedactionRecordsARedactRow() {
        ChatCompletionRequest redacted = request("my ssn is [REDACTED] thanks");
        Guardrail g = fixed("pii", GuardrailMode.ENFORCE, GuardrailDecision.Redact.request(redacted));
        GuardrailService service = service(auditor(1.0, 0.0), g);

        ChatCompletionRequest result = service.applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE);

        assertThat(result).isSameAs(redacted);   // the redaction really applied
        ArgumentCaptor<GuardrailEvent> captor = ArgumentCaptor.forClass(GuardrailEvent.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("redact");
        assertThat(captor.getValue().getMode()).isEqualTo("enforce");
    }

    @Test
    void aMonitorModeBlockRecordsAFlagRowAndDoesNotThrow() {
        Guardrail g = fixed("pii", GuardrailMode.MONITOR,
                new GuardrailDecision.Block("pii.ssn", "would block"));
        GuardrailService service = service(auditor(1.0, 0.0), g);

        assertThatCode(() -> service.applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE))
                .doesNotThrowAnyException();

        ArgumentCaptor<GuardrailEvent> captor = ArgumentCaptor.forClass(GuardrailEvent.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo("flag");
        assertThat(captor.getValue().getMode()).isEqualTo("monitor");
    }

    @Test
    void samplingIsHonored() {
        Guardrail g = fixed("pii", GuardrailMode.MONITOR, new GuardrailDecision.Block("pii.ssn", "would block"));
        service(auditor(0.1, 0.5), g)                              // 0.5 ≥ 0.1 → not sampled
                .applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE);

        verify(recorder, never()).record(any());
    }

    /**
     * GR-7 (M-EXEMPT): the degradation row is sampling-EXEMPT by design — with the sample rate
     * configured to 0 (nothing else writes), a throwing guardrail STILL writes its {@code degraded}
     * row through the real service. The health page claims "counts are exact, not sampled";
     * {@code audit-sample-rate} must not be able to make that a lie. Mutation: route the write
     * through the sampled {@code record(...)} → this goes red.
     */
    @Test
    void aDegradationRowIsSamplingExempt() {
        Guardrail throwing = new Guardrail() {
            @Override public String name() { return "presidio-down"; }
            @Override public boolean enabled() { return true; }
            @Override public GuardrailMode mode() { return GuardrailMode.MONITOR; }
            @Override public java.util.Set<Stage> stages() { return java.util.Set.of(Stage.INPUT); }
            @Override public int order() { return 10; }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                throw new IllegalStateException("analyzer unreachable");
            }
        };
        // rate 0 + random 0.5: the sampled path can never write — only the exempt path can
        GuardrailService service = service(auditor(0.0, 0.5), throwing);
        assertThatCode(() -> service.applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE))
                .doesNotThrowAnyException();

        ArgumentCaptor<GuardrailEvent> captor = ArgumentCaptor.forClass(GuardrailEvent.class);
        verify(recorder).record(captor.capture());
        GuardrailEvent row = captor.getValue();
        assertThat(row.getAction()).isEqualTo("degraded");
        assertThat(row.getGuardrailName()).isEqualTo("presidio-down");
        assertThat(row.getDetail()).containsEntry("failed", "open").containsEntry("via", "monitor");
        assertThat(row.getDetail().values()).as("class name only, never the exception message")
                .noneMatch(v -> String.valueOf(v).contains("analyzer unreachable"));
    }

    @Test
    void aThrowingRecorderNeverAffectsTheDecision() {
        doThrow(new RuntimeException("db down")).when(recorder).record(any());
        Guardrail blocking = fixed("secrets", GuardrailMode.ENFORCE,
                new GuardrailDecision.Block("secret.aws_key", "blocked"));
        GuardrailService service = service(auditor(1.0, 0.0), blocking);

        // The block STILL blocks — the audit failure is swallowed, the decision unchanged.
        assertThatThrownBy(() -> service.applyInput(request(PII_TEXT), "org-1", GuardrailOverride.NONE))
                .isInstanceOf(GuardrailViolationException.class);
    }
}
