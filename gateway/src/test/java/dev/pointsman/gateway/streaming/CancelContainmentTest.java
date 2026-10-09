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
    void aFailingReportCannotSkipTheSettlementEither() {
        // review 36: the report (metric, log) is itself code that can throw inside the cancel
        AtomicReference<SignalType> settled = new AtomicReference<>();
        Disposable d = CancelContainment.contain(throwingOnCancel(), e -> { throw new IllegalStateException("meter down"); })
                .doFinally(settled::set).subscribe();
        d.dispose();
        assertThat(settled.get()).isEqualTo(SignalType.CANCEL);
    }

    @Test
    void anErrorFromTheUpstreamCancelIsNeverSwallowed() {
        Flux<String> fatal = Flux.from(s -> s.onSubscribe(new Subscription() {
            @Override public void request(long n) { }
            @Override public void cancel() { throw new StackOverflowError("fatal"); }
        }));
        List<RuntimeException> reported = new ArrayList<>();
        Disposable d = CancelContainment.contain(fatal, reported::add).subscribe();
        org.assertj.core.api.Assertions.assertThatThrownBy(d::dispose).isInstanceOf(StackOverflowError.class);
        assertThat(reported).isEmpty();
    }

    @Test
    void racingCompletionAndCancellationSettleExactlyOnceAndDeliverNothingAfterTheDispose() throws Exception {
        for (int i = 0; i < 300; i++) {
            java.util.concurrent.atomic.AtomicInteger finals = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean disposed = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicInteger afterDispose = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            Flux<Integer> upstream = Flux.range(0, 50).publishOn(reactor.core.scheduler.Schedulers.parallel())
                    .transform(f -> Flux.from(s -> f.subscribe(new reactor.core.CoreSubscriber<Integer>() {
                        @Override public void onSubscribe(Subscription sub) {
                            s.onSubscribe(new Subscription() {
                                @Override public void request(long n) { sub.request(n); }
                                @Override public void cancel() { sub.cancel(); throw new java.util.ConcurrentModificationException(); }
                            });
                        }
                        @Override public void onNext(Integer v) { s.onNext(v); }
                        @Override public void onError(Throwable t) { s.onError(t); }
                        @Override public void onComplete() { s.onComplete(); }
                    })));
            Disposable d = CancelContainment.contain(upstream, e -> { })
                    .doFinally(sig -> { finals.incrementAndGet(); done.countDown(); })
                    .subscribe(v -> { if (disposed.get()) afterDispose.incrementAndGet(); });
            Thread.onSpinWait();
            d.dispose();
            disposed.set(true);
            assertThat(done.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Thread.sleep(1);
            assertThat(finals.get()).as("doFinally exactly once, iteration " + i).isEqualTo(1);
            // A timing race cannot show whether a delivery STARTED after the cancel: one already past the containment's
            // cancelled check when dispose() is called still finishes after it returned (seen once in a loaded estate,
            // 2026-10-08). So this asserts only "at most that one". The real property - nothing NEW is delivered after
            // the cancel, even by an upstream that keeps emitting - is pinned deterministically by
            // aBrokenUpstreamThatKeepsEmittingAfterTheCancelDeliversNothingMore.
            assertThat(afterDispose.get()).as("at most the one delivery already in flight at the dispose")
                    .isLessThanOrEqualTo(1);
        }
    }

    /**
     * DETERMINISTIC (review 46): the timing-based race above cannot show whether a delivery STARTS after the cancel. Here
     * the upstream is driven by hand: its cancel throws (the D-1 case) and it KEEPS EMITTING after dispose() returned, as
     * a chain whose cleanup failed may. Nothing it emits after the cancel may reach the consumer, and settlement still
     * runs exactly once - the stream was settled at the cancel, so a later chunk would be unaccounted content.
     */
    @Test
    void aBrokenUpstreamThatKeepsEmittingAfterTheCancelDeliversNothingMore() {
        java.util.concurrent.atomic.AtomicReference<org.reactivestreams.Subscriber<? super Integer>> downstream =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger cancels = new java.util.concurrent.atomic.AtomicInteger();
        Flux<Integer> upstream = Flux.from(s -> {
            downstream.set(s);
            s.onSubscribe(new Subscription() {
                @Override public void request(long n) { }
                @Override public void cancel() { cancels.incrementAndGet(); throw new java.util.ConcurrentModificationException(); }
            });
        });
        List<Integer> delivered = new ArrayList<>();
        List<RuntimeException> reported = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger finals = new java.util.concurrent.atomic.AtomicInteger();
        Disposable d = CancelContainment.contain(upstream, reported::add)
                .doFinally(sig -> finals.incrementAndGet()).subscribe(delivered::add);
        downstream.get().onNext(1);                       // before the cancel: delivered
        d.dispose();                                      // the client leaves; the upstream cancel throws
        downstream.get().onNext(2);                       // the broken upstream keeps emitting
        downstream.get().onNext(3);
        downstream.get().onComplete();
        assertThat(delivered).as("only what arrived before the cancel").containsExactly(1);
        assertThat(cancels.get()).isEqualTo(1);
        assertThat(reported).hasSize(1);
        assertThat(finals.get()).as("settled exactly once").isEqualTo(1);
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
