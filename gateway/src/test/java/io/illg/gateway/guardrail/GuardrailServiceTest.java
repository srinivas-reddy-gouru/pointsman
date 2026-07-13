package io.illg.gateway.guardrail;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Engine behaviour: enforce/monitor, redact + compose, fail-open, disabled, and stage isolation. */
class GuardrailServiceTest {

    private SimpleMeterRegistry registry;

    private GuardrailService service(boolean enabled, Guardrail... guardrails) {
        return service(enabled, true, guardrails);
    }

    private GuardrailService service(boolean enabled, boolean allowOverride, Guardrail... guardrails) {
        registry = new SimpleMeterRegistry();
        return new GuardrailService(List.of(guardrails), registry, GuardrailAuditor.disabled(),
                io.illg.gateway.observability.GatewayTracing.disabled(),
                io.illg.gateway.guardrail.settings.GuardrailResolver.globalOnly(), enabled, allowOverride);
    }

    private static ChatCompletionRequest req() {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", "hello")), 256, null, false);
    }

    private static ChatCompletionResponse resp() {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "hi"), "stop")), new Usage(1, 1, 2));
    }

    /** A flexible test-double guardrail. */
    private static Guardrail guard(String name, Stage stage, GuardrailMode mode, int order,
                                   Function<GuardrailContext, GuardrailDecision> fn) {
        return new Guardrail() {
            @Override public String name() { return name; }
            @Override public Set<Stage> stages() { return Set.of(stage); }
            @Override public int order() { return order; }
            @Override public GuardrailMode mode() { return mode; }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) { return fn.apply(ctx); }
        };
    }

    private static GuardrailDecision block(GuardrailContext ctx) {
        return new GuardrailDecision.Block("guardrail_violation", "bad input");
    }

    private double counter(String metric) {
        return registry.find(metric).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    // ── block / monitor ──────────────────────────────────────────────────────────

    @Test
    void enforcedInputBlockThrowsGuardrailViolation() {
        GuardrailService svc = service(true, guard("blk", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        assertThatThrownBy(() -> svc.applyInput(req(), "_anon"))
                .isInstanceOf(GuardrailViolationException.class)
                .hasMessageContaining("[blk]").hasMessageContaining("bad input");
        assertThat(counter("gateway.guardrail.blocks")).isEqualTo(1.0);
    }

    @Test
    void monitorModeBlockDoesNotThrowButFlags() {
        GuardrailService svc = service(true, guard("blk", Stage.INPUT, GuardrailMode.MONITOR, 1, GuardrailServiceTest::block));
        ChatCompletionRequest out = svc.applyInput(req(), "_anon");
        assertThat(out).isEqualTo(req());                      // unchanged, not blocked
        assertThat(counter("gateway.guardrail.flags")).isEqualTo(1.0);
        assertThat(counter("gateway.guardrail.blocks")).isEqualTo(0.0);
    }

    // ── redact ───────────────────────────────────────────────────────────────────

    @Test
    void enforcedRedactReplacesTheRequest() {
        Guardrail redactor = guard("redact", Stage.INPUT, GuardrailMode.ENFORCE, 1,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "redacted")));
        GuardrailService svc = service(true, redactor);
        assertThat(svc.applyInput(req(), "_anon").model()).isEqualTo("redacted");
        assertThat(counter("gateway.guardrail.redactions")).isEqualTo(1.0);
    }

    @Test
    void monitorRedactDoesNotApply() {
        Guardrail redactor = guard("redact", Stage.INPUT, GuardrailMode.MONITOR, 1,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "redacted")));
        GuardrailService svc = service(true, redactor);
        assertThat(svc.applyInput(req(), "_anon").model()).isEqualTo("gpt-4o-mini"); // unchanged
    }

    @Test
    void redactionsComposeInOrder() {
        Guardrail first  = guard("a", Stage.INPUT, GuardrailMode.ENFORCE, 1,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "one")));
        Guardrail second = guard("b", Stage.INPUT, GuardrailMode.ENFORCE, 2,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), ctx.request().model() + "-two")));
        GuardrailService svc = service(true, second, first); // registered out of order
        assertThat(svc.applyInput(req(), "_anon").model()).isEqualTo("one-two"); // b saw a's output
    }

    // ── fail-open / disabled ───────────────────────────────────────────────────────

    @Test
    void aThrowingGuardrailFailsOpen() {
        Guardrail boom = guard("boom", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc = service(true, boom);
        assertThatCode(() -> svc.applyInput(req(), "_anon")).doesNotThrowAnyException();
        assertThat(counter("gateway.guardrail.errors")).isEqualTo(1.0);
    }

    @Test
    void globallyDisabledSkipsEverything() {
        GuardrailService svc = service(false, guard("blk", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        assertThatCode(() -> svc.applyInput(req(), "_anon")).doesNotThrowAnyException();
    }

    @Test
    void disabledRuleIsSkipped() {
        Guardrail off = new Guardrail() {
            @Override public String name() { return "blk"; }
            @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
            @Override public boolean enabled() { return false; }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) { return block(ctx); }
        };
        GuardrailService svc = service(true, off);
        assertThatCode(() -> svc.applyInput(req(), "_anon")).doesNotThrowAnyException();
    }

    // ── stage isolation ─────────────────────────────────────────────────────────────

    @Test
    void inputGuardrailDoesNotRunOnOutputAndViceVersa() {
        GuardrailService svc = service(true,
                guard("in",  Stage.INPUT,  GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block),
                guard("out", Stage.OUTPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        // applyOutput must NOT trip the INPUT guardrail, only the OUTPUT one
        assertThatThrownBy(() -> svc.applyOutput(resp(), req(), "_anon"))
                .isInstanceOf(GuardrailViolationException.class).hasMessageContaining("[out]");
    }

    // ── more engine edge cases ──────────────────────────────────────────────────────

    @Test
    void outputEnforcedBlockThrows() {
        GuardrailService svc = service(true,
                guard("out", Stage.OUTPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        assertThatThrownBy(() -> svc.applyOutput(resp(), req(), "_anon"))
                .isInstanceOf(GuardrailViolationException.class).hasMessageContaining("[out]");
    }

    @Test
    void firstBlockingGuardrailInChainOrderWinsAndShortCircuits() {
        Guardrail a = guard("a", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block);
        Guardrail b = guard("b", Stage.INPUT, GuardrailMode.ENFORCE, 2, ctx -> {
            throw new AssertionError("guardrail after the first enforced block must not run");
        });
        GuardrailService svc = service(true, b, a); // registered out of order; 'a' (order 1) runs first
        assertThatThrownBy(() -> svc.applyInput(req(), "_anon")).hasMessageContaining("[a]");
    }

    @Test
    void nullDecisionIsTreatedAsAllow() {
        GuardrailService svc = service(true, guard("n", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> null));
        assertThatCode(() -> svc.applyInput(req(), "_anon")).doesNotThrowAnyException();
    }

    @Test
    void outputRedactIsAppliedToTheResponse() {
        Guardrail r = guard("r", Stage.OUTPUT, GuardrailMode.ENFORCE, 1,
                ctx -> GuardrailDecision.Redact.response(withId(ctx.response(), "redacted")));
        assertThat(service(true, r).applyOutput(resp(), req(), "_anon").id()).isEqualTo("redacted");
    }

    @Test
    void requiresStreamBufferingOnlyForAnEnforcingBufferingOutputGuardrail() {
        // plain enforcing output guardrail → no buffering needed (e.g. a token backstop)
        assertThat(service(true, guard("plain", Stage.OUTPUT, GuardrailMode.ENFORCE, 1, c -> GuardrailDecision.ALLOW))
                .requiresStreamBuffering()).isFalse();
        // enforcing + requiresBufferedStream → true
        assertThat(service(true, buffering(GuardrailMode.ENFORCE)).requiresStreamBuffering()).isTrue();
        // monitor mode never forces buffering (it can't enforce anyway)
        assertThat(service(true, buffering(GuardrailMode.MONITOR)).requiresStreamBuffering()).isFalse();
    }

    // ── per-request override (X-Guardrails) ─────────────────────────────────────────

    @Test
    void requestOverrideSkipsNamedGuardrailWhenAllowed() {
        GuardrailService svc = service(true, true,
                guard("blk", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        GuardrailOverride ov = svc.resolveOverride(GuardrailOverride.parse("blk"));
        assertThatCode(() -> svc.applyInput(req(), "_anon", ov)).doesNotThrowAnyException(); // skipped, no block
        assertThat(counter("gateway.guardrail.overridden")).isEqualTo(1.0);
    }

    @Test
    void overrideNoneSkipsEveryGuardrail() {
        GuardrailService svc = service(true, true,
                guard("blk", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        GuardrailOverride ov = svc.resolveOverride(GuardrailOverride.parse("none"));
        assertThatCode(() -> svc.applyInput(req(), "_anon", ov)).doesNotThrowAnyException();
    }

    @Test
    void requestOverrideIsIgnoredWhenNotAllowedAndStillBlocks() {
        GuardrailService svc = service(true, false, // allow-request-override = false
                guard("blk", Stage.INPUT, GuardrailMode.ENFORCE, 1, GuardrailServiceTest::block));
        GuardrailOverride ov = svc.resolveOverride(GuardrailOverride.parse("blk"));
        assertThat(ov).isEqualTo(GuardrailOverride.NONE);                 // gated away
        assertThat(counter("gateway.guardrail.override_ignored")).isEqualTo(1.0);
        assertThatThrownBy(() -> svc.applyInput(req(), "_anon", ov))      // so the guardrail still fires
                .isInstanceOf(GuardrailViolationException.class);
    }

    private static Guardrail buffering(GuardrailMode mode) {
        return new Guardrail() {
            @Override public String name() { return "buf"; }
            @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
            @Override public GuardrailMode mode() { return mode; }
            @Override public boolean requiresBufferedStream() { return true; }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) { return GuardrailDecision.ALLOW; }
        };
    }

    private static ChatCompletionRequest withModel(ChatCompletionRequest r, String model) {
        return new ChatCompletionRequest(model, r.messages(), r.maxTokens(), r.temperature(), r.stream());
    }

    private static ChatCompletionResponse withId(ChatCompletionResponse r, String id) {
        return new ChatCompletionResponse(id, r.object(), r.created(), r.model(), r.choices(), r.usage());
    }
}
