package dev.pointsman.gateway.intake;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.ErrorEnvelope;
import dev.pointsman.gateway.exception.ErrorCodes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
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
        try {
            chain.doFilter(request, response);
        } finally {
            if (request.isAsyncStarted()) {
                // SSE path: the request thread is done but the response is still streaming — the
                // permit belongs to the stream and is returned on its terminal signal.
                request.getAsyncContext().addListener(new AsyncListener() {
                    @Override public void onComplete(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onError(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onTimeout(AsyncEvent event) { releaseOnce(released); }
                    @Override public void onStartAsync(AsyncEvent event) {
                        event.getAsyncContext().addListener(this);   // survive re-dispatch
                    }
                });
            } else {
                releaseOnce(released);
            }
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
                "Gateway is at capacity — request shed before any work was done. "
                        + "Retry after the indicated delay.",
                "overloaded_error", null, ErrorCodes.OVERLOADED));
    }
}
