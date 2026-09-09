package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The gateway's null-safe tracing seam. Every gateway span - {@code identity.auth},
 * {@code guardrail.*}, {@code cache.lookup}, {@code router.select}, {@code bandit.reward} - goes
 * through this facade instead of
 * touching the {@link Tracer} directly, because the Tracer bean only exists when
 * {@code pointsman.observability.otel.enabled=true}: with tracing off this class is a bundle of
 * null-checks that never allocates a span, which is what makes the benchmark's "off" arm a true
 * zero rather than a sampled-out zero.
 *
 * <p>Span creation here is in-memory only; export happens on Boot's async BatchSpanProcessor
 * thread. The provider span is deliberately NOT created here — it is Spring AI's own ChatModel
 * observation (verified by {@code SpanTreeShapeTest}); this class only adds the gateway-owned
 * seams around it.
 *
 * <h2>Seam names are {@code domain.action}, and they are BOTH the span name and the metric label</h2>
 * One vocabulary, not two. A seam name becomes the span name AND the {@code stage} tag on
 * {@code gateway.stage}, so an operator who sees a slow stage on a dashboard searches traces for
 * the same string. The names read as {@code domain.action} - {@code identity.auth},
 * {@code model.resolve}, {@code router.select}, {@code provider.attempt}, {@code ratelimit.reserve},
 * {@code cache.lookup}, {@code guardrail.input}, {@code ledger.write} - because both places they
 * land are FLAT namespaces: a Prometheus label and a Tempo span-name search have no tree to give a
 * bare {@code route} or {@code attempt} its meaning. The tree gives it back at read time; the name
 * has to carry it on its own.
 *
 * <h2>Per-stage timing, and what it costs the "off" arm</h2>
 * Every {@link #in} and {@link #begin} also records a {@code gateway.stage} timer tagged with the
 * seam name, WITH OR WITHOUT a tracer. That is deliberate and it changes a property this class used
 * to have: the paragraph above once claimed that with tracing off this was a bundle of null-checks
 * that never allocated, making the benchmark's "off" arm a true zero. It is not that any more. A
 * timer sample is taken on both paths, because a per-stage number that only exists when tracing is
 * enabled measures a configuration nobody ships - the point is to price the stages of the SHIPPED
 * configuration, and the price has to include itself. What the off arm still avoids is span
 * allocation, scope entry and export; what it now pays is one sample and one timer record per seam.
 *
 * <p>The timers are looked up once per seam name and cached, because {@code Timer.builder(...)
 * .register(...)} per call allocates a builder and a tag list on the request path to arrive at a
 * meter that already exists. Seam names are code constants, so the map is bounded by the source.
 */
@Component
public class GatewayTracing {

    private final Tracer tracer;   // null ⇔ tracing off (no bean)

    /** Null means no timing (a fixture that passed none); every timing site is guarded on it. */
    private final MeterRegistry meters;

    /** One {@link Timer} per seam name. Bounded by the source: seam names are code constants. */
    private final Map<String, Timer> stageTimers = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public GatewayTracing(ObjectProvider<Tracer> tracer,
                          MeterRegistry meters,
                          @org.springframework.beans.factory.annotation.Value(
                                  "${pointsman.observability.otel.enabled:true}") boolean enabled) {
        // The flag gates THIS facade directly, not just the bean graph: Boot 3.5's
        // management.tracing.enabled=false removes propagation and every exporter, but
        // deliberately KEEPS a working Tracer creating unexported spans (verified against the
        // 3.5.0 actuator autoconfig — only propagation/exporter configs carry
        // @ConditionalOnEnabledTracing). Our seams must be a literal null-check when off,
        // whatever beans exist.
        this(enabled ? tracer.getIfAvailable() : null, meters);
    }

    /** The pre-timing fixture constructor: kept so hand-built fixtures compile unchanged, and
     *  given its own simple registry so the timing path they exercise is the shipped one. */
    GatewayTracing(Tracer tracer) {
        this(tracer, new SimpleMeterRegistry());
    }

    GatewayTracing(Tracer tracer, MeterRegistry meters) {
        // Boot's TEST support injects Tracer.NOOP into otel-off test contexts (its
        // NoopTracerAutoConfiguration keeps injection points satisfied). Normalize: NOOP counts
        // as disabled, so test-off == prod-off exactly.
        this.tracer = tracer == Tracer.NOOP ? null : tracer;
        this.meters = meters;
    }

    /**
     * A no-op instance for unit fixtures (the same behavior as tracing-off production). It carries
     * a {@link SimpleMeterRegistry} rather than null so fixtures run the same timing code the
     * gateway runs; a fixture that wants neither can use {@code new GatewayTracing(null, null)},
     * which is the only way to get no timing at all.
     */
    public static GatewayTracing disabled() {
        return new GatewayTracing((Tracer) null, new SimpleMeterRegistry());
    }

    public boolean enabled() {
        return tracer != null;
    }

    /**
     * Runs {@code body} inside a child span of the current trace. The span is passed in so the
     * body can tag outcomes it only learns along the way; it is error-marked on throw and always
     * ended. With tracing off the body runs with a null span (tag helpers below are null-safe).
     */
    public <T> T in(String name, Function<Span, T> body) {
        // The sample starts OUTSIDE the tracer branch and stops in the outer finally, so the stage
        // is priced identically whether or not a span was created - including the throw path, where
        // a stage that failed still consumed the time it took to fail.
        Timer.Sample sample = startSample();
        try {
            if (tracer == null) {
                return body.apply(null);
            }
            Span span = tracer.nextSpan().name(name);
            try (Tracer.SpanInScope ignored = tracer.withSpan(span.start())) {
                return body.apply(span);
            } catch (RuntimeException | Error e) {
                span.error(e);
                throw e;
            } finally {
                span.end();
            }
        } finally {
            stopSample(sample, name);
        }
    }

    /** Null when no registry was given; {@link #stopSample} is the matching guard. */
    private Timer.Sample startSample() {
        return meters == null ? null : Timer.start(meters);
    }

    private void stopSample(Timer.Sample sample, String name) {
        if (sample != null) {
            sample.stop(stageTimer(name));
        }
    }

    /**
     * The timer for one seam, created once. A percentile histogram rather than client-side
     * quantiles because these are aggregated across instances: pre-computed quantiles cannot be
     * summed, and a per-stage p99 that is wrong the moment you run two gateways is worse than none.
     */
    private Timer stageTimer(String name) {
        return stageTimers.computeIfAbsent(name, stage -> Timer.builder("gateway.stage")
                .tag("stage", stage)
                .description("wall time inside one gateway pipeline stage, tracing on or off")
                .publishPercentileHistogram()
                .register(meters));
    }

    /** Null-safe span tag (for spans handed out by {@link #in}). */
    public static void tag(Span span, String key, String value) {
        if (span != null && value != null) {
            span.tag(key, value);
        }
    }

    /**
     * Null-safe span EVENT — the O-1 vocabulary for an <b>instantaneous decision</b> (budget reserved,
     * lifecycle redirect, fallback hop, guardrail degraded): a timeline entry on a span you already have,
     * never a new span. Optional {@code kv} pairs ride as span TAGS next to the event — Micrometer's
     * {@link Span} facade carries no per-event attributes, so the event gives the timeline and the tags
     * give the searchability (a declared part of our semconv posture, like the string-typed gen_ai counts).
     */
    public static void event(Span span, String name, String... kv) {
        if (span == null) {
            return;
        }
        span.event(name);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            tag(span, kv[i], kv[i + 1]);
        }
    }

    /** {@link #event(Span, String, String...)} on the CURRENT span (null-safe; no-op outside a trace). */
    public void eventCurrent(String name, String... kv) {
        if (tracer == null) {
            return;
        }
        event(tracer.currentSpan(), name, kv);
    }

    /**
     * Opens a child span as an {@link AutoCloseable} handle — for loop bodies whose {@code continue}/
     * {@code return}/{@code throw} control flow can't live inside {@link #in}'s lambda (the ladder's
     * attempt loop). The span stays in scope until {@code close()}; error-marking is the caller's job at
     * its existing catch sites ({@link SpanHandle#error}). With tracing off this allocates nothing and
     * every method is a no-op — the benchmark's "off" arm stays a true zero.
     */
    public SpanHandle begin(String name) {
        // No shared NOOP handle any more: each begin() carries its OWN sample, so a singleton
        // would have every concurrent caller stopping the same one.
        Timer.Sample sample = startSample();
        Timer timer = meters == null ? null : stageTimer(name);
        if (tracer == null) {
            return new SpanHandle(null, null, sample, timer);
        }
        Span span = tracer.nextSpan().name(name);
        return new SpanHandle(span, tracer.withSpan(span.start()), sample, timer);
    }

    /** The {@link #begin} handle: a span + its scope, closed together. All methods null-safe. */
    public static final class SpanHandle implements AutoCloseable {

        private final Span span;
        private final Tracer.SpanInScope scope;
        private final Timer.Sample sample;
        private final Timer timer;

        private SpanHandle(Span span, Tracer.SpanInScope scope, Timer.Sample sample, Timer timer) {
            this.span = span;
            this.scope = scope;
            this.sample = sample;
            this.timer = timer;
        }

        /** The underlying span (null when tracing is off) — for the static {@code tag}/{@code event}. */
        public Span span() {
            return span;
        }

        public void tag(String key, String value) {
            GatewayTracing.tag(span, key, value);
        }

        public void event(String name, String... kv) {
            GatewayTracing.event(span, name, kv);
        }

        public void error(Throwable t) {
            if (span != null && t != null) {
                span.error(t);
            }
        }

        @Override
        public void close() {
            if (scope != null) {
                scope.close();
            }
            if (span != null) {
                span.end();
            }
            // Last, so the stage's time covers the span's own end() the way in()'s finally does.
            if (sample != null && timer != null) {
                sample.stop(timer);
            }
        }
    }

    /** Tags the CURRENT span (e.g. Boot's server span, for request-level enrichment). */
    public void tagCurrent(String key, String value) {
        if (tracer == null || value == null) {
            return;
        }
        Span current = tracer.currentSpan();
        if (current != null) {
            current.tag(key, value);
        }
    }

    /** The current span (a direct handle for cross-thread tagging), or null. */
    public Span currentSpan() {
        return tracer == null ? null : tracer.currentSpan();
    }

    /** The current trace id (for the usage_events correlation column), or null. */
    public String currentTraceId() {
        Span current = currentSpan();
        return current == null ? null : current.context().traceId();
    }

    /** Captures the current trace context to parent a span created on another thread later. */
    public TraceContext captureContext() {
        return tracer == null ? null : tracer.currentTraceContext().context();
    }

    /**
     * Rebuilds a trace context from ids that travelled off this process - the decision envelope's
     * need (M-2): a rating correlated on a DIFFERENT instance still parents its reward span to the
     * originating request's trace, because the envelope carried the ids. Null when tracing is off
     * or the ids are absent, which is the same "untraced" the capture returns.
     */
    public TraceContext contextFrom(String traceId, String spanId, boolean sampled) {
        if (tracer == null || traceId == null || spanId == null) {
            return null;
        }
        try {
            return tracer.traceContextBuilder().traceId(traceId).spanId(spanId).sampled(sampled).build();
        } catch (RuntimeException unusable) {
            return null;   // a tracer that cannot rebuild is an untraced reward, never a failed one
        }
    }

    /**
     * Emits a span parented to a PREVIOUSLY captured context — the reward span's mechanism: the
     * context is captured on the request thread at enqueue time, the span is created on the
     * dispatch thread at delivery time, and it lands in the originating request's trace. No-op
     * when tracing is off or the capture happened outside any trace.
     */
    public void emitInContext(TraceContext parent, String name, Consumer<Span> body) {
        if (tracer == null || parent == null) {
            body.accept(null);   // tracing off / captured outside a trace: run the body untraced
            return;
        }
        try (var ignored = tracer.currentTraceContext().newScope(parent)) {
            Span span = tracer.nextSpan().name(name).start();
            // O-3: the emitted span goes IN SCOPE (withSpan), so instrumented client calls made by the
            // body — the reward's POST /policy/reward — nest UNDER it and inject ITS traceparent: the
            // policy service continues the originating request's trace, child of bandit.reward.
            try (Tracer.SpanInScope inScope = tracer.withSpan(span)) {
                body.accept(span);
            } catch (RuntimeException | Error e) {
                span.error(e);
                throw e;   // never swallow — the caller's failure accounting must still fire
            } finally {
                span.end();
            }
        }
    }
}
