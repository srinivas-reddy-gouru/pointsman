package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.exception.ProviderTimeoutException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;

/**
 * NG-1 (TIME axis) — the mid-stream idle timeout, proven <b>on virtual time, without sleeping</b>. The idle
 * companion runs on a {@link VirtualTimeScheduler} the test advances, so "the stream went quiet for N ms" is
 * a deterministic step, not a wall-clock wait. This is exactly the seam the whole hardening effort exists to
 * establish: a TIME-axis behaviour we can test by advancing a clock, never by {@code Thread.sleep}.
 *
 * <p><b>Red-first:</b> {@link #stalledStreamTerminatesOnceTheIdleWindowElapses()} fails against today's
 * behaviour (no idle timeout — a post-first-chunk stall is caught only by the coarse total SSE timeout) and
 * passes once the operator exists. <b>Mutation:</b> revert {@code apply()} to a passthrough (or neuter the
 * per-chunk reset) and the stall test reddens again.
 */
class StreamIdleTimeoutTest {

    private static final long IDLE_MS = 1_000L;

    private final VirtualTimeScheduler vts = VirtualTimeScheduler.create();
    private final StreamIdleTimeout idle = new StreamIdleTimeout(vts, IDLE_MS);

    /** RED-FIRST + primary proof: first chunk commits, the stream goes quiet, the idle window elapses → terminate. */
    @Test
    void stalledStreamTerminatesOnceTheIdleWindowElapses() {
        Sinks.Many<String> source = Sinks.many().unicast().onBackpressureBuffer();

        StepVerifier.create(idle.apply(source.asFlux(), "gpt-4o-mini"))
                .then(() -> source.tryEmitNext("chunk-1"))      // first chunk commits
                .expectNext("chunk-1")
                .then(() -> vts.advanceTimeBy(Duration.ofMillis(IDLE_MS)))   // then silence past the idle window
                .expectError(ProviderTimeoutException.class)    // → terminated (not held open for 5 min)
                .verify(Duration.ofSeconds(5));
    }

    /** Each chunk RESETS the idle window: two sub-threshold gaps with a chunk between never time out. */
    @Test
    void eachChunkResetsTheIdleWindow() {
        Sinks.Many<String> source = Sinks.many().unicast().onBackpressureBuffer();

        StepVerifier.create(idle.apply(source.asFlux(), "gpt-4o-mini"))
                .then(() -> source.tryEmitNext("c1"))
                .expectNext("c1")
                .then(() -> vts.advanceTimeBy(Duration.ofMillis(600)))       // 0.6s < 1s idle
                .then(() -> source.tryEmitNext("c2"))                        // resets the window
                .expectNext("c2")
                .then(() -> vts.advanceTimeBy(Duration.ofMillis(600)))       // another 0.6s (cumulative 1.2s, but reset)
                .then(() -> source.tryEmitNext("c3"))
                .expectNext("c3")
                .then(source::tryEmitComplete)
                .verifyComplete();                                          // clean end — the reset held
    }

    /** Pre-first-byte is the ladder's boundary, not this operator's: no timeout before the first chunk. */
    @Test
    void noTimeoutBeforeTheFirstChunk() {
        Sinks.Many<String> source = Sinks.many().unicast().onBackpressureBuffer();

        StepVerifier.create(idle.apply(source.asFlux(), "gpt-4o-mini"))
                .then(() -> vts.advanceTimeBy(Duration.ofMillis(IDLE_MS * 10)))   // long silence, but no chunk yet
                .then(() -> source.tryEmitNext("first"))
                .expectNext("first")
                .then(source::tryEmitComplete)
                .verifyComplete();
    }
}
