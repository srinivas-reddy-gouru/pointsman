package dev.pointsman.gateway.intake;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.ErrorEnvelope;
import dev.pointsman.gateway.exception.ErrorCodes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The GLOBAL intake ceiling — the front-door cousin of the per-key concurrency dimension, protecting
 * the <em>process</em> rather than partitioning tenants. The load-test soak's autopsy showed what an
 * ungoverned front door does under offered-load &gt; capacity: in-flight requests (virtual threads +
 * their buffers) accumulate without bound until the heap dies. Virtual threads removed the accidental
 * brake a 200-platform-thread pool used to provide, so the bound must be explicit.
 *
 * <p>A {@link Semaphore} of {@code pointsman.intake.max-in-flight} permits gates every {@code /v1/**}
 * request <b>before</b> auth (shedding must cost ~nothing — no Postgres/Redis work for a request
 * we're refusing) and after the correlation filter (a shed response still carries
 * {@code X-Request-ID}). Over the ceiling → an immediate <b>503</b> with {@code Retry-After} and the
 * four-field envelope ({@code type=overloaded_error}, {@code code=overloaded}): fail-fast with
 * backpressure signalling, never a silent queue. Admin and actuator stay ungated so operators can
 * observe and act on a saturated instance.
 *
 * <p><b>Async correctness is the crux:</b> for SSE the request thread returns while the response
 * streams, so the permit is released by an {@link AsyncListener} on complete/error/timeout — never
 * when {@code doFilter} returns. One release per admitted request, guarded.
 *
 * <p><b>Where the listener is attached decides whether it can be lost.</b> Until review finding 8.13
 * it was attached in this filter's {@code finally}, after the chain returned, from
 * {@code request.getAsyncContext()}. By then the stream may already have completed on a Reactor
 * thread (a cache-hit replay, an immediate in-band error): {@code isAsyncStarted()} had read true,
 * {@code getAsyncContext()} then threw, or {@code addListener} landed after the completion event had
 * fired - either way the permit was never returned, and this semaphore has no eviction backstop, so
 * every lost permit shrank the ceiling for the life of the process. The listener is now attached
 * INSIDE {@code startAsync}, through a request wrapper, on the request thread, before the
 * {@link AsyncContext} is handed to anyone who could complete it. The finally no longer touches the
 * async context at all: it releases only when async was never started.
 *
 * <p>{@code gateway.intake.in_flight} gauges the admitted load; {@code gateway.intake.shed} counts
 * refusals. Sizing: permits × provider latency ≈ sustainable RPS — the default (256) suits a
 * mid-size instance; tune per deployment, and load-test scenario 7 proves the shed behavior.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class IntakeBackpressureFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(IntakeBackpressureFilter.class);

    private final Semaphore permits;
    private final int maxInFlight;
    private final Counter shed;
    private final ObjectMapper objectMapper;

    public IntakeBackpressureFilter(@Value("${pointsman.intake.max-in-flight:256}") int maxInFlight,
                                    MeterRegistry metrics, ObjectMapper objectMapper) {
        this.maxInFlight = maxInFlight;
        this.permits = new Semaphore(maxInFlight);
        this.objectMapper = objectMapper;
        this.shed = metrics.counter("gateway.intake.shed");
        Gauge.builder("gateway.intake.in_flight", () -> this.maxInFlight - permits.availablePermits())
                .description("admitted /v1 requests currently in flight (global intake ceiling: "
                        + maxInFlight + ")")
                .register(metrics);
        log.info("Intake backpressure gate: max-in-flight={} on /v1/** (shed → 503 overloaded)", maxInFlight);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");   // admin + actuator stay ungated
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!permits.tryAcquire()) {
            shed.increment();
            writeShedResponse(response);
            return;
        }
        AtomicBoolean released = new AtomicBoolean(false);
        PermitBoundRequest bound = new PermitBoundRequest(request, released);
        try {
            chain.doFilter(bound, response);
        } finally {
            if (!bound.asyncStarted()) {
                // Synchronous request: the permit's life is the chain's.
                releaseOnce(released);
            }
            // Async (SSE): the listener attached inside startAsync owns the release - it may already
            // have fired. Nothing is read off the async context here, on purpose (see the class doc).
        }
    }

    /**
     * The request as the chain sees it. {@code startAsync} is the ONE moment the permit's release
     * can be bound to the stream with no window: the {@link AsyncContext} exists, the caller has
     * not received it yet, and this is still the request thread.
     */
    public int configuredMaxInFlight() { return maxInFlight; }

    private final class PermitBoundRequest extends HttpServletRequestWrapper {

        private final AtomicBoolean released;
        private volatile boolean asyncStarted;

        private PermitBoundRequest(HttpServletRequest request, AtomicBoolean released) {
            super(request);
            this.released = released;
        }

        @Override
        public AsyncContext startAsync() {
            return bind(super.startAsync());
        }

        @Override
        public AsyncContext startAsync(ServletRequest servletRequest, ServletResponse servletResponse) {
            return bind(super.startAsync(servletRequest, servletResponse));
        }

        private AsyncContext bind(AsyncContext context) {
            if (!asyncStarted) {   // a re-dispatch's second startAsync is covered by onStartAsync below
                asyncStarted = true;
                context.addListener(new AsyncListener() {
                    @Override public void onComplete(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onError(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onTimeout(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onStartAsync(AsyncEvent event) {
                        event.getAsyncContext().addListener(this);   // survive re-dispatch
                    }
                });
            }
            return context;
        }

        boolean asyncStarted() {
            return asyncStarted;
        }
    }

    private void releaseOnce(AtomicBoolean released) {
        if (released.compareAndSet(false, true)) {
            permits.release();
        }
    }

    private void writeShedResponse(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");   // capacity clears at provider-latency timescale
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ErrorEnvelope.of(
                "Gateway is at capacity - request shed before any work was done. "
                        + "Retry after the indicated delay.",
                "overloaded_error", null, ErrorCodes.OVERLOADED));
    }
}
