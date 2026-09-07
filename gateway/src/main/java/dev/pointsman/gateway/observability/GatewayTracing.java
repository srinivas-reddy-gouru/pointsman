package dev.pointsman.gateway.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The gateway's null-safe tracing seam. Every gateway span — {@code auth}, {@code guardrail.*},
 * {@code cache.lookup}, {@code route}, {@code bandit.reward} — goes through this facade instead of
 * touching the {@link Tracer} directly, because the Tracer bean only exists when
 * {@code pointsman.observability.otel.enabled=true}: with tracing off this class is a bundle of
 * null-checks that never allocates a span, which is what makes the benchmark's "off" arm a true
 * zero rather than a sampled-out zero.
 *
 * <p>Span creation here is in-memory only; export happens on Boot's async BatchSpanProcessor
 * thread. The provider span is deliberately NOT created here — it is Spring AI's own ChatModel
 * observation (verified by {@code SpanTreeShapeTest}); this class only adds the gateway-owned
 * seams around it.
 */
@Component
public class GatewayTracing {

    private final Tracer tracer;   // null ⇔ tracing off (no bean)

    @org.springframework.beans.factory.annotation.Autowired
    public GatewayTracing(ObjectProvider<Tracer> tracer,
                          @org.springframework.beans.factory.annotation.Value(
                                  "${pointsman.observability.otel.enabled:true}") boolean enabled) {
        // The flag gates THIS facade directly, not just the bean graph: Boot 3.5's
        // management.tracing.enabled=false removes propagation and every exporter, but
        // deliberately KEEPS a working Tracer creating unexported spans (verified against the
        // 3.5.0 actuator autoconfig — only propagation/exporter configs carry
        // @ConditionalOnEnabledTracing). Our seams must be a literal null-check when off,
        // whatever beans exist.
        this(enabled ? tracer.getIfAvailable() : null);
    }

    GatewayTracing(Tracer tracer) {
        // Boot's TEST support injects Tracer.NOOP into otel-off test contexts (its
        // NoopTracerAutoConfiguration keeps injection points satisfied). Normalize: NOOP counts
        // as disabled, so test-off == prod-off exactly.
        this.tracer = tracer == Tracer.NOOP ? null : tracer;
    }

    /** A no-op instance for unit fixtures (the same behavior as tracing-off production). */
    public static GatewayTracing disabled() {
        return new GatewayTracing((Tracer) null);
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
        if (tracer == null) {
            return SpanHandle.NOOP;
        }
        Span span = tracer.nextSpan().name(name);
        return new SpanHandle(span, tracer.withSpan(span.start()));
    }

    /** The {@link #begin} handle: a span + its scope, closed together. All methods null-safe. */
    public static final class SpanHandle implements AutoCloseable {
        static final SpanHandle NOOP = new SpanHandle(null, null);

        private final Span span;
        private final Tracer.SpanInScope scope;

        private SpanHandle(Span span, Tracer.SpanInScope scope) {
            this.span = span;
            this.scope = scope;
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
