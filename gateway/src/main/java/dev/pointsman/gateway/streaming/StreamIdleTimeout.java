package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.exception.ProviderTimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * NG-1 (TIME axis) — the mid-stream IDLE timeout. Once the first chunk has committed, a stream that goes
 * silent for longer than {@code pointsman.streaming.stream-idle-timeout-ms} is a stall, not pacing: terminate it
 * (through the controller's existing post-first-chunk terminal path) instead of holding the client socket
 * open until the coarse 5-minute total SSE timeout eventually fires. The idle window RESETS on every chunk.
 *
 * <p><b>Pre-first-byte is deliberately NOT this operator's concern.</b> The first companion is
 * {@link Mono#never()}, so this never fires before the first chunk — the pre-first-byte deadline (and the
 * only place a model may still switch) stays with the fallback ladder ({@code stream-first-chunk-timeout-ms}
 * in {@code ModelRouter}). Post-commit there is <b>no model switch</b>: a fired idle timeout emits
 * {@code onError} <em>downstream</em> (to the controller), never back into the ladder's {@code onErrorResume}.
 *
 * <p><b>TIME-axis testable without sleeping.</b> The idle companion runs on an <em>injected</em>
 * {@link Scheduler} — {@code Schedulers.parallel()} in production, a {@code VirtualTimeScheduler} the test
 * advances in the unit test. It never touches a raw {@code ScheduledExecutorService} or the default
 * scheduler, so idle detection is deterministically controllable.
 */
@Component
public class StreamIdleTimeout {

    private final Scheduler scheduler;
    private final long idleTimeoutMs;

    public StreamIdleTimeout(Scheduler streamTimeoutScheduler,
                             @Value("${pointsman.streaming.stream-idle-timeout-ms:45000}") long idleTimeoutMs) {
        this.scheduler = streamTimeoutScheduler;
        this.idleTimeoutMs = idleTimeoutMs;
    }

    /**
     * Wrap {@code source} with the post-first-chunk idle timeout; a fired timeout surfaces as a typed
     * {@link ProviderTimeoutException} on {@code servedModel}. No-op when disabled ({@code idleTimeoutMs <= 0}).
     */
    public long configuredIdleTimeoutMs() { return idleTimeoutMs; }

    public <T> Flux<T> apply(Flux<T> source, String servedModel) {
        if (idleTimeoutMs <= 0) {
            return source;   // disabled
        }
        Duration idle = Duration.ofMillis(idleTimeoutMs);
        // firstTimeout = never (pre-first-byte is the ladder's); per-chunk companion = a fresh idle delay that
        // reactor cancels + re-arms on each onNext (the reset). A fired companion → onError(TimeoutException),
        // which we surface as a typed timeout on the served model for the in-band SSE error.
        return source
                .timeout(Mono.never(), chunk -> Mono.delay(idle, scheduler))
                .onErrorMap(TimeoutException.class,
                        te -> new ProviderTimeoutException("gateway", servedModel, te));
    }
}
