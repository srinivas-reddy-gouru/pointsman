package dev.pointsman.gateway.api;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposables;
import reactor.core.publisher.SignalType;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SseEmitterWritesTest {
    @Test void closedEmitterBecomesDisconnectRatherThanSubscriberError() throws Exception {
        var emitter = mock(SseEmitter.class);
        var event = SseEmitter.event().data("chunk");
        var closed = new IllegalStateException("ResponseBodyEmitter has already completed with error: Broken pipe");
        doThrow(closed).when(emitter).send(event);
        assertThatThrownBy(() -> SseEmitterWrites.send(emitter, event))
                .isInstanceOf(IOException.class).hasCause(closed);
    }

    @Test void unrelatedIllegalStateRemainsAnError() throws Exception {
        var emitter = mock(SseEmitter.class);
        var event = SseEmitter.event().data("chunk");
        var failure = new IllegalStateException("unrelated implementation defect");
        doThrow(failure).when(emitter).send(event);
        assertThatThrownBy(() -> SseEmitterWrites.send(emitter, event)).isSameAs(failure);
    }

    @Test void ordinaryWritesAndIoFailuresKeepTheirMeaning() throws Exception {
        var emitter = mock(SseEmitter.class);
        var event = SseEmitter.event().data("[DONE]");
        SseEmitterWrites.send(emitter, event);
        verify(emitter).send(event);
        var failure = new IOException("broken pipe");
        doThrow(failure).when(emitter).send(event);
        assertThatThrownBy(() -> SseEmitterWrites.send(emitter, event)).isSameAs(failure);
    }

    @Test void disconnectDisposesAnInstalledSubscriptionAndSettlesOnce() throws Exception {
        var emitter = mock(SseEmitter.class);
        var event = SseEmitter.event().data("chunk");
        doThrow(new IllegalStateException("ResponseBodyEmitter has already completed"))
                .when(emitter).send(event);
        var subscription = Disposables.swap();
        var terminal = new AtomicReference<SignalType>();
        var settlements = new AtomicInteger();
        var errors = new AtomicInteger();
        var sink = reactor.core.publisher.Sinks.many().unicast().<String>onBackpressureBuffer();
        subscription.update(sink.asFlux().doFinally(signal -> {
            terminal.set(signal); settlements.incrementAndGet();
        }).subscribe(chunk -> {
            try { SseEmitterWrites.send(emitter, event); }
            catch (IOException disconnected) { subscription.dispose(); }
        }, failure -> errors.incrementAndGet()));
        sink.tryEmitNext("chunk");
        assertThat(terminal.get()).isEqualTo(SignalType.CANCEL);
        assertThat(settlements).hasValue(1);
        assertThat(errors).hasValue(0);
        assertThat(subscription.isDisposed()).isTrue();
    }
}
