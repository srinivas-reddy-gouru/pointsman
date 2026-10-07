package dev.pointsman.gateway.streaming;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A STREAM WHOSE UPSTREAM CANCEL THROWS MUST STILL SETTLE.
 *
 * <p>Qualification drill cqb2-g4drv, 7 October 2026: one cancelled stream in about 1,800 left its request unsettled and
 * both budget reservations ADMITTED. The gateway logged one {@code onErrorDropped} with a
 * {@code ConcurrentModificationException} from {@code FluxBuffer$BufferOverlappingSubscriber.clear}, reached from
 * {@code subscription.dispose()} after the client's write failed. The overlapping buffer sits in the provider's streaming
 * chain; the client's cancel crosses {@code publishOn} synchronously and races the producer thread still inside that
 * buffer's {@code onNext}. Reactor's {@code doFinally} calls the upstream cancel BEFORE its own callback, so a cancel that
 * throws skips the settlement entirely - silently, since the throw is dropped.
 *
 * <p>The race itself is not reproducible on demand; the mechanism is. An upstream whose cancel throws stands in for it.
 */
class CancelContainmentTest {

    /** An upstream that emits one item and whose cancel throws, as the overlapping buffer's did. */
    private static Flux<String> throwingOnCancel() {
        return Flux.from(s -> {
            s.onSubscribe(new Subscription() {
                boolean sent;
                @Override public void request(long n) {
                    if (!sent) { sent = true; s.onNext("chunk"); }
                }
                @Override public void cancel() {
                    throw new java.util.ConcurrentModificationException("overlapping buffer cleared during onNext");
                }
            });
        });
    }

    @Test
    void controlPlainReactorSkipsDoFinallyWhenTheUpstreamCancelThrows() {
        // The negative control that makes the repair necessary: without containment, CANCEL never reaches the callback.
        AtomicReference<SignalType> settled = new AtomicReference<>();
        Disposable d = throwingOnCancel().doFinally(settled::set).subscribe();
        try { d.dispose(); } catch (RuntimeException expectedToEscape) { /* the throw reaches the disposer */ }
        assertThat(settled.get()).as("Reactor runs the upstream cancel first; when it throws doFinally never runs").isNull();
    }

    @Test
    void containedCancelStillRunsTheSettlementAndReportsTheFailure() {
        AtomicReference<SignalType> settled = new AtomicReference<>();
        List<RuntimeException> reported = new ArrayList<>();
        Disposable d = CancelContainment.contain(throwingOnCancel(), reported::add).doFinally(settled::set).subscribe();
        d.dispose();
        assertThat(settled.get()).as("the settlement runs on CANCEL although the upstream cancel threw")
                .isEqualTo(SignalType.CANCEL);
        assertThat(reported).singleElement().isInstanceOf(java.util.ConcurrentModificationException.class);
    }

    @Test
    void aHealthyStreamPassesThroughUnchanged() {
        List<RuntimeException> reported = new ArrayList<>();
        AtomicReference<SignalType> settled = new AtomicReference<>();
        List<Integer> seen = CancelContainment.contain(Flux.range(1, 5), reported::add)
                .doFinally(settled::set).collectList().block();
        assertThat(seen).containsExactly(1, 2, 3, 4, 5);
        assertThat(settled.get()).isEqualTo(SignalType.ON_COMPLETE);
        assertThat(reported).isEmpty();
    }

    @Test
    void anOrdinaryCancelReachesTheUpstreamAndReportsNothing() {
        List<RuntimeException> reported = new ArrayList<>();
        AtomicReference<Boolean> upstreamCancelled = new AtomicReference<>(false);
        AtomicReference<SignalType> settled = new AtomicReference<>();
        Disposable d = CancelContainment.contain(Flux.<Integer>never().doOnCancel(() -> upstreamCancelled.set(true)),
                reported::add).doFinally(settled::set).subscribe();
        d.dispose();
        assertThat(upstreamCancelled.get()).isTrue();
        assertThat(settled.get()).isEqualTo(SignalType.CANCEL);
        assertThat(reported).isEmpty();
    }

    @Test
    void theSubscribersContextReachesTheUpstream() {
        String seen = CancelContainment.contain(Flux.deferContextual(c -> Flux.just(c.<String>get("k"))), e -> { })
                .contextWrite(c -> c.put("k", "v")).blockFirst();
        assertThat(seen).isEqualTo("v");
    }

}
