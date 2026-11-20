package dev.pointsman.gateway.streaming;

import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Operators;
import reactor.util.context.Context;

import java.util.function.Consumer;

/**
 * Keeps a stream's settlement from depending on its upstream's cancel returning normally.
 *
 * <p>{@code doFinally} cancels upstream FIRST and runs its callback after; if the upstream cancel throws, the callback
 * never runs and Reactor drops the throw. Qualification drill cqb2-g4drv (7 October 2026) caught exactly that on one
 * cancelled stream in about 1,800: the provider chain's overlapping buffer threw a {@code ConcurrentModificationException}
 * while the client's cancel raced its producer thread, and the request stayed unsettled with both reservations held.
 *
 * <p>Applied directly beneath the settling {@code doFinally}, this operator passes every signal through unchanged and
 * catches a {@link RuntimeException} thrown by the upstream cancel, handing it to {@code onFailure} (count and log it)
 * so the cancel completes and the settlement runs. The upstream cancel has been invoked either way; what threw is that
 * chain's own cleanup, which nothing downstream can finish for it: containment does NOT prove that the upstream library
 * released what its failed cleanup held. A {@link RuntimeException} from {@code onFailure} itself is contained too;
 * an {@link Error} is never swallowed.
 *
 * <p>Once cancelled, nothing more is delivered downstream (review 46). An upstream whose cancel threw may keep emitting:
 * its cleanup is exactly what failed. The stream was settled at the cancel, so a chunk delivered after it would be
 * content nothing accounted for. Late {@code onNext} and {@code onComplete} are dropped; a late error goes to Reactor's
 * dropped-error hook. Reactor's own operators already stop starting new deliveries after a cancel; this makes the
 * guarantee hold for an upstream that does not.
 */
public final class CancelContainment {

    private CancelContainment() {
    }

    public static <T> Flux<T> contain(Flux<T> upstream, Consumer<RuntimeException> onFailure) {
        return upstream.transform(Operators.<T, T>lift((scannable, actual) -> new Containing<>(actual, onFailure)));
    }

    private static final class Containing<T> implements CoreSubscriber<T>, Subscription {
        private final CoreSubscriber<? super T> actual;
        private final Consumer<RuntimeException> onFailure;
        private Subscription upstream;
        private volatile boolean cancelled;

        Containing(CoreSubscriber<? super T> actual, Consumer<RuntimeException> onFailure) {
            this.actual = actual;
            this.onFailure = onFailure;
        }

        @Override public Context currentContext() { return actual.currentContext(); }
        @Override public void onSubscribe(Subscription s) { this.upstream = s; actual.onSubscribe(this); }
        @Override public void onNext(T t) {
            if (!cancelled) {
                actual.onNext(t);
            }
        }

        @Override public void onError(Throwable t) {
            if (cancelled) {
                Operators.onErrorDropped(t, actual.currentContext());
            } else {
                actual.onError(t);
            }
        }

        @Override public void onComplete() {
            if (!cancelled) {
                actual.onComplete();
            }
        }
        @Override public void request(long n) { upstream.request(n); }

        @Override
        public void cancel() {
            cancelled = true;   // before the upstream cancel: whatever it does next, nothing more goes downstream
            try {
                upstream.cancel();
            } catch (RuntimeException cancelFailure) {
                try {
                    onFailure.accept(cancelFailure);
                } catch (RuntimeException reportFailure) {
                    // The report (a counter, a log line) must not recreate the skipped settlement it reports; nothing is
                    // left to tell, so the cancel completes. Errors (VirtualMachineError and the like) still propagate.
                    cancelFailure.addSuppressed(reportFailure);
                }
            }
        }
    }
}
