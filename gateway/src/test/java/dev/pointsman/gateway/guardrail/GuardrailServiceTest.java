package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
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
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), enabled, allowOverride);
    }

    /** A service over a specific resolver (GR-1: the fail-behavior pins vary settings/tenant layers). */
    private GuardrailService serviceWith(dev.pointsman.gateway.guardrail.settings.GuardrailResolver resolver,
                                         Guardrail... guardrails) {
        registry = new SimpleMeterRegistry();
        return new GuardrailService(List.of(guardrails), registry, GuardrailAuditor.disabled(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), resolver, true, true);
    }

    /** A resolver over one global settings row and (optionally) one tenant override row. */
    private static dev.pointsman.gateway.guardrail.settings.GuardrailResolver resolverWithGlobal(
            dev.pointsman.gateway.guardrail.settings.GuardrailSetting globalRow,
            dev.pointsman.gateway.guardrail.settings.GuardrailTenantSetting tenantRow) {
        var globalRepo = org.mockito.Mockito.mock(dev.pointsman.gateway.guardrail.settings.GuardrailSettingRepository.class);
        org.mockito.Mockito.when(globalRepo.findAll()).thenReturn(List.of(globalRow));
        var settings = new dev.pointsman.gateway.guardrail.settings.GuardrailSettings(globalRepo);
        settings.reload();
        var tenantRepo = org.mockito.Mockito.mock(dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingRepository.class);
        org.mockito.Mockito.when(tenantRepo.findAll())
                .thenReturn(tenantRow == null ? List.of() : List.of(tenantRow));
        var tenant = new dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings(tenantRepo);
        tenant.reload();
        return new dev.pointsman.gateway.guardrail.settings.GuardrailResolver(settings, tenant);
    }

    /** GR-1 observability pin: captures eventCurrent attrs (GatewayTracing is otherwise fire-and-forget). */
    static class CapturingTracing extends dev.pointsman.gateway.observability.GatewayTracing {
        final List<String[]> events = new java.util.ArrayList<>();

        CapturingTracing() {
            super(new org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer>() {
                @Override public io.micrometer.tracing.Tracer getObject(Object... args) { return null; }
                @Override public io.micrometer.tracing.Tracer getIfAvailable() { return null; }
                @Override public io.micrometer.tracing.Tracer getIfUnique() { return null; }
                @Override public io.micrometer.tracing.Tracer getObject() { return null; }
            }, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), false);
        }

        @Override
        public void eventCurrent(String name, String... kv) {
            String[] rec = new String[kv.length + 1];
            rec[0] = name;
            System.arraycopy(kv, 0, rec, 1, kv.length);
            events.add(rec);
        }

        /** The value of {@code key} on the most recent {@code eventName} event, or null. */
        String attr(String eventName, String key) {
            for (int i = events.size() - 1; i >= 0; i--) {
                String[] rec = events.get(i);
                if (rec[0].equals(eventName)) {
                    for (int k = 1; k + 1 < rec.length; k += 2) {
                        if (rec[k].equals(key)) {
                            return rec[k + 1];
                        }
                    }
                }
            }
            return null;
        }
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

    private double taggedCounter(String metric, String tagKey, String tagValue) {
        return registry.find(metric).tag(tagKey, tagValue).counters().stream()
                .mapToDouble(c -> c.count()).sum();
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
        // GR-1 repurpose: fail-open is CORRECT here — in MONITOR (it was ENFORCE when this test
        // pinned the pre-Ruling-R blanket fail-open; the enforce case now lives in
        // enforceGuardrailFailsClosed, where it fails closed).
        Guardrail boom = guard("boom", Stage.INPUT, GuardrailMode.MONITOR, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc = service(true, boom);
        assertThatCode(() -> svc.applyInput(req(), "_anon")).doesNotThrowAnyException();
        assertThat(counter("gateway.guardrail.errors")).isEqualTo(1.0);
        assertThat(taggedCounter("gateway.guardrail.errors", "failed", "open"))
                .as("the degradation says it failed OPEN").isEqualTo(1.0);
    }

    // ── GR-1 (Ruling R): fail behavior follows the EFFECTIVE mode ────────────────

    /**
     * The reproduction pin: pre-GR-1, this exact scenario passed traffic through (the old
     * aThrowingGuardrailFailsOpen asserted it, in ENFORCE — it went RED when the fix landed).
     * An ENFORCE guardrail that cannot run must fail CLOSED, with the DISTINCT retryable code —
     * "the safety check couldn't run", never "content blocked by policy".
     */
    @Test
    void enforceGuardrailFailsClosed() {
        Guardrail down = guard("pii-classifier", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new IllegalStateException("classifier unavailable");
        });
        GuardrailService svc = service(true, down);
        assertThatThrownBy(() -> svc.applyInput(req(), "_anon"))
                .isInstanceOf(GuardrailUnavailableException.class)
                .satisfies(e -> {
                    var gu = (GuardrailUnavailableException) e;
                    assertThat(gu.getCode()).as("distinct from guardrail_violation — retryable semantics")
                            .isEqualTo(dev.pointsman.gateway.exception.ErrorCodes.GUARDRAIL_UNAVAILABLE);
                    assertThat(gu.getHttpStatus()).isEqualTo(503);
                    assertThat(gu.isRetryable()).isTrue();
                    assertThat(gu.getMessage()).contains("could not run")
                            .doesNotContain("rejected by gateway guardrail")   // never reads as a policy block
                            .doesNotContain("classifier unavailable");          // never the underlying message (content-safety)
                });
        assertThat(taggedCounter("gateway.guardrail.errors", "failed", "closed"))
                .as("the degradation says it failed CLOSED").isEqualTo(1.0);
        // the OUTPUT stage fails closed identically (the post-generation withholding wrinkle)
        Guardrail downOut = guard("resp-check", Stage.OUTPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new IllegalStateException("down");
        });
        GuardrailService svc2 = service(true, downOut);
        assertThatThrownBy(() -> svc2.applyOutput(resp(), req(), "_anon"))
                .isInstanceOf(GuardrailUnavailableException.class);
    }

    /** The per-rule operator opt-in: fail_open_on_error=true flips ONE enforce rule back to open. */
    @Test
    void failOpenOnErrorOverrideFlipsEnforceBackToOpen() {
        Guardrail boom = guard("boom", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc = serviceWith(resolverWithGlobal(
                new dev.pointsman.gateway.guardrail.settings.GuardrailSetting(
                        "boom", true, "enforce", java.util.Map.of("fail_open_on_error", true)), null), boom);
        assertThatCode(() -> svc.applyInput(req(), "_anon"))
                .as("the conscious operator opt-in fails open despite ENFORCE").doesNotThrowAnyException();
        assertThat(taggedCounter("gateway.guardrail.errors", "failed", "open")).isEqualTo(1.0);
    }

    /**
     * The effective-mode nuance: a rule MONITOR globally but tenant-tightened to ENFORCE fails
     * CLOSED for that tenant (they asked for enforce; they get enforce's guarantee) while an
     * unrelated tenant still gets MONITOR's fail-open. Raw g.mode() would fail open for both.
     */
    @Test
    void tenantTightenedRuleFailsClosedForThatTenant() {
        java.util.UUID org = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111");
        Guardrail boom = guard("boom", Stage.INPUT, GuardrailMode.MONITOR, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc = serviceWith(resolverWithGlobal(
                new dev.pointsman.gateway.guardrail.settings.GuardrailSetting("boom", true, "monitor", java.util.Map.of()),
                new dev.pointsman.gateway.guardrail.settings.GuardrailTenantSetting(
                        org, "boom", true, "enforce", java.util.Map.of())), boom);
        assertThatThrownBy(() -> svc.applyInput(req(), org.toString()))
                .as("the tenant who tightened monitor→enforce gets fail-closed")
                .isInstanceOf(GuardrailUnavailableException.class);
        assertThatCode(() -> svc.applyInput(req(), "_anon"))
                .as("an un-tightened tenant keeps monitor's fail-open").doesNotThrowAnyException();
    }

    // ── GR-2 (Rulings G-A/G-B): the outcome accumulator + the header grammar ─────

    @Test
    void monitorFlagLandsInTheOutcomeAndTheHeaderGrammar() {
        Guardrail blk = guard("blocked-pattern", Stage.INPUT, GuardrailMode.MONITOR, 1, GuardrailServiceTest::block);
        GuardrailService svc = service(true, blk);
        GuardrailOutcome outcome = new GuardrailOutcome();
        ChatCompletionRequest out = svc.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(out).as("monitor never alters the payload").isEqualTo(req());
        assertThat(outcome.headerValue()).isEqualTo("flagged=blocked-pattern");
    }

    @Test
    void countedRedactionDisclosesRuleAndCount() {
        Guardrail redactor = guard("pii", Stage.INPUT, GuardrailMode.ENFORCE, 1,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "redacted"), 3));
        GuardrailService svc = service(true, redactor);
        GuardrailOutcome outcome = new GuardrailOutcome();
        svc.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(outcome.headerValue()).isEqualTo("transformed=pii:3");
    }

    @Test
    void uncountedRedactionDisclosesWithoutAFabricatedNumber() {
        Guardrail redactor = guard("legacy", Stage.INPUT, GuardrailMode.ENFORCE, 1,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "redacted")));   // pre-GR-2 factory
        GuardrailService svc = service(true, redactor);
        GuardrailOutcome outcome = new GuardrailOutcome();
        svc.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(outcome.headerValue())
                .as("unknown count → bare rule name, never an invented ':0'").isEqualTo("transformed=legacy");
    }

    @Test
    void degradedOpenLandsInTheOutcomeButFailClosedDoesNot() {
        Guardrail boomOpen = guard("probe", Stage.INPUT, GuardrailMode.MONITOR, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc = service(true, boomOpen);
        GuardrailOutcome outcome = new GuardrailOutcome();
        svc.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(outcome.headerValue()).isEqualTo("degraded=probe:open");

        // fail-CLOSED records nothing: the 503 guardrail_unavailable envelope IS its disclosure
        Guardrail boomClosed = guard("hard", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService svc2 = service(true, boomClosed);
        GuardrailOutcome outcome2 = new GuardrailOutcome();
        assertThatThrownBy(() -> svc2.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome2))
                .isInstanceOf(GuardrailUnavailableException.class);
        assertThat(outcome2.isEmpty()).as("only the SILENT path needs a voice").isTrue();
    }

    @Test
    void cleanChainYieldsNoHeaderAtAll() {
        Guardrail quiet = guard("quiet", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> GuardrailDecision.ALLOW);
        GuardrailService svc = service(true, quiet);
        GuardrailOutcome outcome = new GuardrailOutcome();
        svc.applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(outcome.isEmpty()).isTrue();
        assertThat(outcome.headerValue()).as("silence = clean: null, never an empty header").isNull();
    }

    @Test
    void allThreeSegmentsComposeInTheRuledOrder() {
        GuardrailOutcome outcome = new GuardrailOutcome();
        Guardrail flagger = guard("jailbreak", Stage.INPUT, GuardrailMode.MONITOR, 1, GuardrailServiceTest::block);
        Guardrail redactor = guard("pii", Stage.INPUT, GuardrailMode.ENFORCE, 2,
                ctx -> GuardrailDecision.Redact.request(withModel(ctx.request(), "r"), 2));
        Guardrail thrower = guard("secrets", Stage.INPUT, GuardrailMode.MONITOR, 3, ctx -> {
            throw new RuntimeException("down");
        });
        service(true, flagger, redactor, thrower).applyInput(req(), "_anon", GuardrailOverride.NONE, outcome);
        assertThat(outcome.headerValue())
                .isEqualTo("flagged=jailbreak; transformed=pii:2; degraded=secrets:open");
    }

    /**
     * Observability: the degraded trace event carries failed=open|closed, correct in both paths.
     * GR-7 (conscious pin edit, named in the commit): the event now ALSO carries {@code via} —
     * closed carries {@code via=enforce} (the documented pick: a uniform tag key, never
     * absent-vs-present), open-by-mode carries {@code via=monitor}. Additive for consumers:
     * a new attribute key beside the existing ones.
     */
    @Test
    void degradedEventCarriesTheFailedDirection() {
        CapturingTracing tracing = new CapturingTracing();
        Guardrail boomEnforce = guard("boom", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        registry = new SimpleMeterRegistry();
        GuardrailService closed = new GuardrailService(List.of(boomEnforce), registry, GuardrailAuditor.disabled(),
                tracing, dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), true, true);
        assertThatThrownBy(() -> closed.applyInput(req(), "_anon"))
                .isInstanceOf(GuardrailUnavailableException.class);
        assertThat(tracing.attr("guardrail.degraded", "pointsman.guardrail.degraded.failed")).isEqualTo("closed");
        assertThat(tracing.attr("guardrail.degraded", "pointsman.guardrail.degraded.via")).isEqualTo("enforce");

        tracing.events.clear();
        Guardrail boomMonitor = guard("boom", Stage.INPUT, GuardrailMode.MONITOR, 1, ctx -> {
            throw new RuntimeException("kaboom");
        });
        GuardrailService open = new GuardrailService(List.of(boomMonitor), registry, GuardrailAuditor.disabled(),
                tracing, dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), true, true);
        assertThatCode(() -> open.applyInput(req(), "_anon")).doesNotThrowAnyException();
        assertThat(tracing.attr("guardrail.degraded", "pointsman.guardrail.degraded.failed")).isEqualTo("open");
        assertThat(tracing.attr("guardrail.degraded", "pointsman.guardrail.degraded.via")).isEqualTo("monitor");
    }

    /**
     * GR-7 (M-VIA): monitor-open and override-open are DIFFERENT incidents — a mode's design vs a
     * configured risk acceptance, exercised — and they must be distinguishable by {@code via} in
     * all three signals: the errors counter, the degraded trace event, and the audit row (whose
     * write is also proven sampling-exempt here: the auditor is at rate 0). Mutation: collapse
     * {@code via} to one value → red.
     */
    @Test
    void monitorOpenAndOverrideOpenAreDistinguishableByViaInAllThreeSignals() {
        // monitor-open
        CapturingTracing tracing = new CapturingTracing();
        var recorder = org.mockito.Mockito.mock(GuardrailEventRecorder.class);
        GuardrailAuditor exemptOnly = new GuardrailAuditor(0.0, recorder, () -> 0.5);
        Guardrail boomMonitor = guard("vendor", Stage.INPUT, GuardrailMode.MONITOR, 1, ctx -> {
            throw new RuntimeException("down");
        });
        registry = new SimpleMeterRegistry();
        GuardrailService monitorSvc = new GuardrailService(List.of(boomMonitor), registry, exemptOnly,
                tracing, dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), true, true);
        assertThatCode(() -> monitorSvc.applyInput(req(), "_anon")).doesNotThrowAnyException();
        assertThat(registry.find("gateway.guardrail.errors").tag("via", "monitor").counter())
                .as("counter: via=monitor").isNotNull();
        assertThat(tracing.attr("guardrail.degraded", "pointsman.guardrail.degraded.via")).isEqualTo("monitor");

        // override-open: ENFORCE + the fail_open_on_error operator opt-in
        CapturingTracing tracing2 = new CapturingTracing();
        Guardrail boomEnforce = guard("vendor", Stage.INPUT, GuardrailMode.ENFORCE, 1, ctx -> {
            throw new RuntimeException("down");
        });
        var registry2 = new SimpleMeterRegistry();
        GuardrailService overrideSvc = new GuardrailService(List.of(boomEnforce), registry2, exemptOnly,
                tracing2, resolverWithGlobal(new dev.pointsman.gateway.guardrail.settings.GuardrailSetting(
                        "vendor", true, "enforce", java.util.Map.of("fail_open_on_error", true)), null),
                true, true);
        assertThatCode(() -> overrideSvc.applyInput(req(), "_anon")).doesNotThrowAnyException();
        assertThat(registry2.find("gateway.guardrail.errors").tag("via", "override").counter())
                .as("counter: via=override — the risk receipt's raw material").isNotNull();
        assertThat(tracing2.attr("guardrail.degraded", "pointsman.guardrail.degraded.via")).isEqualTo("override");

        // the audit rows (written despite rate 0 — the exemption at the service call site)
        var captor = org.mockito.ArgumentCaptor.forClass(GuardrailEvent.class);
        org.mockito.Mockito.verify(recorder, org.mockito.Mockito.times(2)).record(captor.capture());
        assertThat(captor.getAllValues()).extracting(e -> e.getDetail().get("via"))
                .as("audit: the two opens attributed differently")
                .containsExactly("monitor", "override");
        assertThat(captor.getAllValues()).allSatisfy(e -> {
            assertThat(e.getAction()).isEqualTo("degraded");
            assertThat(e.getDetail()).containsEntry("failed", "open");
        });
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
