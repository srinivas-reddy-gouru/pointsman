package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;

/**
 * Evaluates the guardrail chain for the request (INPUT) and response (OUTPUT) stages.
 *
 * <p>Spring injects every {@link Guardrail} bean; this service partitions them by stage, sorts by
 * {@link Guardrail#order()}, and on each call walks the chain applying each guardrail's
 * {@link GuardrailMode}: a {@code Block} in {@code ENFORCE} throws {@link GuardrailViolationException}
 * (→ existing OpenAI error envelope); in {@code MONITOR} it only logs + flags. A {@code Redact} in
 * {@code ENFORCE} swaps in the transformed request/response and feeds it to the next guardrail.
 *
 * <h2>Fail behavior follows mode (GR-1, Ruling R)</h2>
 * <p>A guardrail that throws an <em>unexpected</em> error fails according to its EFFECTIVE mode:
 * <b>MONITOR fails open</b> (non-blocking by design — degrade to {@code ALLOW}, count, trace);
 * <b>ENFORCE fails closed</b> (throw {@link GuardrailUnavailableException}, the distinct retryable
 * {@code guardrail_unavailable} code — "the safety check couldn't run" ≠ "content blocked").
 * The old blanket fail-open misapplied invariant #1: that invariant covers a QUALITY degradation
 * (routing falls back); silently dropping a declared-mandatory safety control is a different category.
 * A per-rule operator override ({@code fail_open_on_error} in {@code guardrail_settings.params},
 * default false) can consciously opt one enforce rule back into fail-open. Loud either way: the
 * failure is observable in both modes because the original harm was the silence. A deliberate
 * {@code Block} is not an error and is honoured.
 */
@Service
public class GuardrailService {

    private static final Logger log = LoggerFactory.getLogger(GuardrailService.class);

    private final List<Guardrail> inputChain;
    private final List<Guardrail> outputChain;
    private final boolean enabled;
    private final MeterRegistry metrics;

    private final boolean allowRequestOverride;
    private final GuardrailAuditor auditor;
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;

    private final dev.pointsman.gateway.guardrail.settings.GuardrailResolver resolver;

    public GuardrailService(List<Guardrail> guardrails,
                            MeterRegistry metrics,
                            GuardrailAuditor auditor,
                            dev.pointsman.gateway.observability.GatewayTracing tracing,
                            dev.pointsman.gateway.guardrail.settings.GuardrailResolver resolver,
                            @Value("${pointsman.guardrails.enabled:true}") boolean enabled,
                            @Value("${pointsman.guardrails.allow-request-override:false}") boolean allowRequestOverride) {
        this.metrics = metrics;
        this.auditor = auditor;
        this.tracing = tracing;
        this.resolver = resolver;
        this.enabled = enabled;
        this.allowRequestOverride = allowRequestOverride;
        this.inputChain = sortedFor(guardrails, Stage.INPUT);
        this.outputChain = sortedFor(guardrails, Stage.OUTPUT);
        log.info("GuardrailService initialised: {} input, {} output guardrails (globally enabled={}, "
                + "request-override allowed={})", inputChain.size(), outputChain.size(), enabled, allowRequestOverride);
        // Log each rule's resolved enabled/mode so a config that silently didn't take effect is visible
        // at boot (cf. LiteLLM #18363 "model-level guardrails do not take effect").
        guardrails.stream()
                .sorted(Comparator.comparingInt(Guardrail::order))
                .forEach(g -> log.info("  guardrail [{}] stages={} enabled={} mode={} order={}",
                        g.name(), g.stages(), g.enabled(), g.mode(), g.order()));
    }

    /** The chain's master switch, for projections that must not restate the default. */
    public boolean globallyEnabled() {
        return enabled;
    }

    /** Whether a request header may skip named rules, for the same reason. */
    public boolean requestOverrideAllowed() {
        return allowRequestOverride;
    }

    /**
     * Gate a per-request {@code X-Guardrails} override against {@code allow-request-override}. When the
     * operator hasn't opted in, the override is ignored (and counted), so guardrails can't be bypassed
     * by an untrusted caller. Returns the effective override to apply.
     */
    public GuardrailOverride resolveOverride(GuardrailOverride raw) {
        if (raw == null || raw.isNone()) {
            return GuardrailOverride.NONE;
        }
        if (!allowRequestOverride) {
            metrics.counter("gateway.guardrail.override_ignored").increment();
            log.warn("X-Guardrails override present but pointsman.guardrails.allow-request-override=false - ignoring");
            return GuardrailOverride.NONE;
        }
        return raw;
    }

    /** {@link #requiresStreamBuffering(GuardrailOverride, String)} with no override / no tenant. */
    public boolean requiresStreamBuffering() {
        return requiresStreamBuffering(GuardrailOverride.NONE, null);
    }

    /** {@link #requiresStreamBuffering(GuardrailOverride, String)} with no tenant scope. */
    public boolean requiresStreamBuffering(GuardrailOverride override) {
        return requiresStreamBuffering(override, null);
    }

    /** {@link #requiresStreamBuffering(GuardrailOverride, String, dev.pointsman.gateway.core.scope.ScopePath)}
     *  with no path - resolves by string, for callers without a credential's derivation. */
    public boolean requiresStreamBuffering(GuardrailOverride override, String tenantId) {
        return requiresStreamBuffering(override, tenantId, null);
    }

    /**
     * Whether a {@code stream:true} request must be buffered and replayed (rather than streamed live) so
     * an enforcing OUTPUT guardrail can redact/block before any chunk is sent (audit A-G3). False when
     * the only output guardrails are metadata-only backstops (or are skipped by {@code override}), so
     * normal streaming stays live.
     *
     * <p>Resolves enabled/mode through the SAME mechanism the output chain will: a scope tightening
     * an OUTPUT rule monitor→enforce (or enabling it) must trigger buffering. The path matters here
     * exactly as much as in the chain - a GROUP row that escalates an output rule is only reachable
     * through the walk, and resolving this decision by string while the chain resolves by path
     * would enforce without buffering.
     */
    public boolean requiresStreamBuffering(GuardrailOverride override, String tenantId,
                                           dev.pointsman.gateway.core.scope.ScopePath path) {
        return enabled && outputChain.stream().anyMatch(g -> effEnabled(g, tenantId, path)
                && effMode(g, tenantId, path) == GuardrailMode.ENFORCE
                && g.requiresBufferedStream() && !override.shouldSkip(g.name()));
    }

    /** P5c effective enabled/mode = the global-effective (P5b accessors) clamped by the tenant layer.
     *  A caller-supplied scope path resolves along the walk; a null path resolves by string, as always. */
    private boolean effEnabled(Guardrail g, String tenantId, dev.pointsman.gateway.core.scope.ScopePath path) {
        return path != null ? resolver.effectiveEnabledAt(g, g.enabled(), path)
                : resolver.effectiveEnabled(g, g.enabled(), tenantId);
    }

    private GuardrailMode effMode(Guardrail g, String tenantId, dev.pointsman.gateway.core.scope.ScopePath path) {
        return path != null ? resolver.effectiveModeAt(g, g.mode(), path)
                : resolver.effectiveMode(g, g.mode(), tenantId);
    }

    private static List<Guardrail> sortedFor(List<Guardrail> all, Stage stage) {
        return all.stream()
                .filter(g -> g.stages().contains(stage))
                .sorted(Comparator.comparingInt(Guardrail::order))
                .toList();
    }

    /** {@link #applyInput(ChatCompletionRequest, String, GuardrailOverride)} with no override. */
    public ChatCompletionRequest applyInput(ChatCompletionRequest request, String tenantId) {
        return applyInput(request, tenantId, GuardrailOverride.NONE);
    }

    /** {@link #applyInput(ChatCompletionRequest, String, GuardrailOverride, GuardrailOutcome)}
     *  with a discarded outcome (pre-GR-2 callers/tests — behavior identical). */
    public ChatCompletionRequest applyInput(ChatCompletionRequest request, String tenantId,
                                            GuardrailOverride override) {
        return applyInput(request, tenantId, override, new GuardrailOutcome());
    }

    /**
     * Run the INPUT chain. Returns the request to proceed with (possibly redacted); throws
     * {@link GuardrailViolationException} if an enforced guardrail blocks. {@code override} (already
     * gated by {@link #resolveOverride}) skips named guardrails for this request. {@code outcome}
     * (GR-2) accumulates the caller-visible verdicts — flags, redaction counts, degraded-open rules —
     * request-owned and explicit, the {@code RoutingOutcome.Capture} pattern.
     */
    public ChatCompletionRequest applyInput(ChatCompletionRequest request, String tenantId,
                                            GuardrailOverride override, GuardrailOutcome outcome) {
        return applyInput(request, tenantId, null, override, outcome);
    }

    /**
     * The path-taking entry point. The path rides IN ADDITION TO the tenant string, not instead of
     * it: the string cannot be recovered from a path (a scope id is a one-way hash of the
     * organisation id) and both consumers still need theirs. A null path means "resolve the way
     * this request always has".
     *
     * <p>When a path is present, effEnabled/effMode and the per-scope-param rules resolve ALONG IT
     * (the resolver's *At walk); the two mechanisms agree by construction for an organisation-backed
     * credential, because every settings row carries the scope derived from its organisation.
     */
    public ChatCompletionRequest applyInput(ChatCompletionRequest request, String tenantId,
                                            dev.pointsman.gateway.core.scope.ScopePath path,
                                            GuardrailOverride override, GuardrailOutcome outcome) {
        if (!enabled) {
            return request;
        }
        // The guardrail.input span covers the whole chain walk; a Block's
        // GuardrailViolationException error-marks it on the way out.
        return tracing.in("guardrail.input", span -> applyInputChain(request, tenantId, path, override, outcome));
    }

    private ChatCompletionRequest applyInputChain(ChatCompletionRequest request, String tenantId,
                                                  dev.pointsman.gateway.core.scope.ScopePath path,
                                                  GuardrailOverride override, GuardrailOutcome outcome) {
        ChatCompletionRequest current = request;
        for (Guardrail g : inputChain) {
            if (!effEnabled(g, tenantId, path)) {
                continue;
            }
            if (override.shouldSkip(g.name())) {
                metrics.counter("gateway.guardrail.overridden", "name", g.name(), "stage", "input").increment();
                continue;
            }
            GuardrailMode mode = effMode(g, tenantId, path);
            GuardrailDecision decision = safeInspect(g, new GuardrailContext(Stage.INPUT, current, null, tenantId, path), mode, outcome);
            metrics.counter("gateway.guardrail.evaluations", "name", g.name(), "stage", "input").increment();
            switch (decision) {
                case GuardrailDecision.Allow ignored -> { }
                case GuardrailDecision.Block block -> enforceOrFlag(g, block, "input", tenantId, mode, outcome);
                case GuardrailDecision.Redact redact -> {
                    if (mode == GuardrailMode.ENFORCE && redact.request() != null) {
                        metrics.counter("gateway.guardrail.redactions", "name", g.name(), "stage", "input").increment();
                        auditor.record(tenantId, g.name(), "input", "redact", mode, java.util.Map.of());
                        emitEvaluation(g, "redacted", mode);
                        outcome.transformed(g.name(), redact.count());   // G-B: the disclosure
                        current = redact.request();
                    } else {
                        flag(g, "input", tenantId, mode, outcome);
                    }
                }
            }
        }
        return current;
    }

    /** {@link #applyOutput(ChatCompletionResponse, ChatCompletionRequest, String, GuardrailOverride)} with no override. */
    public ChatCompletionResponse applyOutput(ChatCompletionResponse response,
                                              ChatCompletionRequest request, String tenantId) {
        return applyOutput(response, request, tenantId, GuardrailOverride.NONE);
    }

    /** {@link #applyOutput(ChatCompletionResponse, ChatCompletionRequest, String, GuardrailOverride,
     *  GuardrailOutcome)} with a discarded outcome (pre-GR-2 callers/tests — behavior identical). */
    public ChatCompletionResponse applyOutput(ChatCompletionResponse response,
                                              ChatCompletionRequest request, String tenantId,
                                              GuardrailOverride override) {
        return applyOutput(response, request, tenantId, override, new GuardrailOutcome());
    }

    /**
     * Run the OUTPUT chain. Returns the response to return (possibly redacted); throws
     * {@link GuardrailViolationException} if an enforced guardrail blocks. {@code override} skips named
     * guardrails for this request. {@code outcome} (GR-2) accumulates the caller-visible verdicts.
     */
    public ChatCompletionResponse applyOutput(ChatCompletionResponse response,
                                              ChatCompletionRequest request, String tenantId,
                                              GuardrailOverride override, GuardrailOutcome outcome) {
        return applyOutput(response, request, tenantId, null, override, outcome);
    }

    /** The path-taking output entry point - see {@link #applyInput} for why the string stays. */
    public ChatCompletionResponse applyOutput(ChatCompletionResponse response,
                                              ChatCompletionRequest request, String tenantId,
                                              dev.pointsman.gateway.core.scope.ScopePath path,
                                              GuardrailOverride override, GuardrailOutcome outcome) {
        if (!enabled) {
            return response;
        }
        return tracing.in("guardrail.output", span -> applyOutputChain(response, request, tenantId, path, override, outcome));
    }

    private ChatCompletionResponse applyOutputChain(ChatCompletionResponse response,
                                                    ChatCompletionRequest request, String tenantId,
                                                    dev.pointsman.gateway.core.scope.ScopePath path,
                                                    GuardrailOverride override, GuardrailOutcome outcome) {
        ChatCompletionResponse current = response;
        for (Guardrail g : outputChain) {
            if (!effEnabled(g, tenantId, path)) {
                continue;
            }
            if (override.shouldSkip(g.name())) {
                metrics.counter("gateway.guardrail.overridden", "name", g.name(), "stage", "output").increment();
                continue;
            }
            GuardrailMode mode = effMode(g, tenantId, path);
            GuardrailDecision decision = safeInspect(g, new GuardrailContext(Stage.OUTPUT, request, current, tenantId, path), mode, outcome);
            metrics.counter("gateway.guardrail.evaluations", "name", g.name(), "stage", "output").increment();
            switch (decision) {
                case GuardrailDecision.Allow ignored -> { }
                case GuardrailDecision.Block block -> enforceOrFlag(g, block, "output", tenantId, mode, outcome);
                case GuardrailDecision.Redact redact -> {
                    if (mode == GuardrailMode.ENFORCE && redact.response() != null) {
                        metrics.counter("gateway.guardrail.redactions", "name", g.name(), "stage", "output").increment();
                        current = redact.response();
                        auditor.record(tenantId, g.name(), "output", "redact", mode, java.util.Map.of());
                        emitEvaluation(g, "redacted", mode);
                        outcome.transformed(g.name(), redact.count());   // G-B: the disclosure
                    } else {
                        flag(g, "output", tenantId, mode, outcome);
                    }
                }
            }
        }
        return current;
    }

    private void enforceOrFlag(Guardrail g, GuardrailDecision.Block block, String stage, String tenantId,
                               GuardrailMode mode, GuardrailOutcome outcome) {
        if (mode == GuardrailMode.ENFORCE) {
            metrics.counter("gateway.guardrail.blocks", "name", g.name(), "stage", stage).increment();
            log.warn("guardrail [{}] blocked {}: {}", g.name(), stage, block.message());
            // Durable evidence BEFORE the throw — the block itself must appear in the trail. The
            // Block message/code are content-safe by contract (never the offending content).
            auditor.record(tenantId, g.name(), stage, "block", mode,
                    java.util.Map.of("code", block.code(), "message", block.message()));
            // O-4: the block as an evaluation signal BEFORE the throw (eventCurrent attaches to the
            // guardrail span synchronously; the same throw then error-marks that span via in()).
            emitEvaluation(g, "blocked", mode);
            throw new GuardrailViolationException(g.name(), block.message());
        }
        log.warn("guardrail [{}] would block {} (monitor): {}", g.name(), stage, block.message());
        flag(g, stage, tenantId, mode, outcome);
    }

    private void flag(Guardrail g, String stage, String tenantId, GuardrailMode mode, GuardrailOutcome outcome) {
        metrics.counter("gateway.guardrail.flags", "name", g.name(), "stage", stage, "mode", "monitor").increment();
        auditor.record(tenantId, g.name(), stage, "flag", mode, java.util.Map.of());
        emitEvaluation(g, "flagged", mode);
        outcome.flag(g.name());   // GR-2: the monitor verdict, visible to the caller (Ruling G-A)
    }

    /**
     * O-4 — the guardrail outcome as a SemConv GenAI <b>evaluation</b> signal (the
     * {@code gen_ai.evaluation.*} namespace, Development status) on the enclosing
     * {@code guardrail.input}/{@code guardrail.output} span. This is a REPRESENTATION of the same
     * outcome {@link GuardrailAuditor#record} already persists — no detection, no behavior change — so a
     * backend can chart safety/quality and a blocked request is legible in the trace (its span is already
     * error-marked by {@link dev.pointsman.gateway.observability.GatewayTracing#in} when the block's
     * {@code GuardrailViolationException} unwinds; this adds the semantic label).
     *
     * <p>The rule id is the evaluation name; the outcome is the score <em>label</em>
     * ({@code blocked}/{@code redacted}/{@code flagged}/{@code skipped}). v0.1 guardrails are boolean —
     * they produce no numeric score, so {@code gen_ai.evaluation.score.value} is omitted (the label IS
     * the signal); an ML guardrail with a confidence would add it here. A clean pass emits nothing
     * (absence = passed — the per-request evaluation denominator lives on the bounded
     * {@code gateway.guardrail.evaluations} counter, not one event per no-op). {@code pointsman.guardrail.mode}
     * is ours — SemConv has no enforce/monitor word.
     *
     * <p>Runs at the four {@code auditor.record} sites + the fail-open site, all inside the guardrail
     * span's scope ({@code in()} uses {@code withSpan}), so {@code eventCurrent} attaches to the right
     * span. Null-safe: tracing off → no event, exactly as today.
     */
    private void emitEvaluation(Guardrail g, String label, GuardrailMode mode) {
        tracing.eventCurrent("gen_ai.evaluation.result",
                "gen_ai.evaluation.name", g.name(),
                "gen_ai.evaluation.score.label", label,
                "pointsman.guardrail.mode", mode.name().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * GR-1 (Ruling R): a throwing guardrail fails according to {@code effectiveMode} — the caller's
     * already-resolved per-tenant mode, NOT {@code g.mode()}: the P5c clamp can tighten monitor→enforce
     * per tenant, and a tenant who tightened deserves the fail-closed they asked for.
     *
     * <p>ENFORCE (no override) → fail-closed: {@link GuardrailUnavailableException}, the distinct
     * retryable {@code guardrail_unavailable} code. On the OUTPUT stage this withholds a response the
     * caller was billed for — correct (never leak un-checked content to save a generation), and the
     * distinct code is what keeps it honest. MONITOR, or {@code fail_open_on_error=true} (the per-rule
     * operator opt-in, global-settings-only — a tenant must not be able to loosen fail behavior) →
     * fail-open as before. Both paths carry {@code failed=open|closed} on the errors counter and the
     * degraded trace event; note the semantic shift for consumers: post-GR-1, {@code degraded} on an
     * enforce rule can mean <em>traffic was blocked</em>, not only <em>skipped</em> — the tag is the
     * disambiguator.
     */
    private GuardrailDecision safeInspect(Guardrail g, GuardrailContext ctx, GuardrailMode effectiveMode,
                                          GuardrailOutcome outcome) {
        try {
            GuardrailDecision d = g.inspect(ctx);
            return d == null ? GuardrailDecision.ALLOW : d;
        } catch (RuntimeException e) {
            boolean failClosed = effectiveMode == GuardrailMode.ENFORCE && !resolver.failOpenOnError(g.name());
            String failed = failClosed ? "closed" : "open";
            // GR-7: WHY it failed the way it did — monitor-open and override-open are different
            // incidents (a mode's design vs a configured risk acceptance, exercised), and the
            // health page's risk receipt cannot exist without the distinction. Closed carries
            // via=enforce (uniform tag key on every degradation — an absent-vs-present tag key
            // would split the meter, and uniformity is the additive time-series change).
            String via = effectiveMode == GuardrailMode.MONITOR ? "monitor"
                    : failClosed ? "enforce" : "override";
            if (!failClosed) {
                // GR-2: only the SILENT path needs a voice — fail-closed's 503 IS its disclosure.
                outcome.degradedOpen(g.name());
            }
            metrics.counter("gateway.guardrail.errors", "name", g.name(), "failed", failed, "via", via)
                    .increment();
            log.warn("guardrail [{}] threw, failing {} (via {}): {}", g.name(), failed, via, e.toString());
            // O-1: the degradation must be VISIBLE in the trace — this runs inside the
            // guardrail.input/output span's scope, so the event lands on that span. Which rule +
            // the failure class + which way it failed; never the exception message (content-safety).
            tracing.eventCurrent("guardrail.degraded",
                    "pointsman.guardrail.degraded.rule", g.name(),
                    "pointsman.guardrail.degraded.why", e.getClass().getSimpleName(),
                    "pointsman.guardrail.degraded.failed", failed,
                    "pointsman.guardrail.degraded.via", via);
            // GR-7: the degradation as a QUERYABLE row — counters and span events can't answer
            // "how many, per rule, per bucket, over 24h". Sampling-EXEMPT (recordAlways): the
            // health page's counts are exact by construction, and audit-sample-rate must not be
            // able to make that a lie. Before the throw — loud-either-way includes the row.
            auditor.recordAlways(ctx.tenantId(), g.name(),
                    ctx.stage() == Stage.OUTPUT ? "output" : "input", "degraded", effectiveMode,
                    java.util.Map.of("failed", failed, "via", via,
                            "why", e.getClass().getSimpleName()));
            // O-4: the couldn't-run case reads as an evaluation signal too (label=skipped, at the
            // EFFECTIVE mode — the raw-mode read here was the same bug in miniature).
            emitEvaluation(g, "skipped", effectiveMode);
            if (failClosed) {
                throw new GuardrailUnavailableException(g.name());
            }
            return GuardrailDecision.ALLOW;
        }
    }
}
