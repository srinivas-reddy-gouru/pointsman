package dev.pointsman.gateway.routing.jev;

import org.junit.jupiter.api.Test;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class JevTransportTest {
    @Test void boundedSubscriberAcceptsExactLimitAcrossChunks() {
        var b = new JevHttpTransport.BoundedBody(3);var s = mock(Flow.Subscription.class);b.onSubscribe(s);
        b.onNext(List.of(ByteBuffer.wrap(new byte[]{1,2}), ByteBuffer.wrap(new byte[]{3})));b.onComplete();
        assertThat(b.getBody().toCompletableFuture().join()).containsExactly((byte)1, (byte)2, (byte)3);
        verify(s, never()).cancel();
    }
    @Test void overflowingBodyCancelsBeforeRetainingOversizeChunk() {
        var b = new JevHttpTransport.BoundedBody(2);var s = mock(Flow.Subscription.class);b.onSubscribe(s);
        b.onNext(List.of(ByteBuffer.wrap(new byte[]{1,2,3})));b.onComplete();
        assertThat(b.getBody().toCompletableFuture()).isCompletedExceptionally();verify(s).cancel();
        // and the overflow is a TYPED failure the classifier can name, not an anonymous exception
        assertThatThrownBy(() -> b.getBody().toCompletableFuture().join())
                .hasCauseInstanceOf(JevTransportException.class)
                .extracting(t -> ((JevTransportException) t.getCause()).reason()).isEqualTo(JevReason.RESPONSE_LIMIT);
    }
    @Test void bodyFailureCannotBecomePartialSuccessfulReply() {
        var b = new JevHttpTransport.BoundedBody(3);b.onSubscribe(mock(Flow.Subscription.class));
        b.onNext(List.of(ByteBuffer.wrap(new byte[]{1})));b.onError(new IllegalStateException());b.onComplete();
        assertThat(b.getBody().toCompletableFuture()).isCompletedExceptionally();
    }

    private static HttpClient clientReturning(CompletableFuture<HttpResponse<byte[]>> future) {
        HttpClient client = mock(HttpClient.class);
        when(client.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenReturn(future);
        return client;
    }

    @Test void wholeExchangeDeadlineCancelsUnfinishedResponse() {
        CompletableFuture<HttpResponse<byte[]>> pending = new CompletableFuture<>();
        HttpClient client = clientReturning(pending);
        var transport = new JevHttpTransport(JevRoutingTest.properties("timeout-ms", "10", "connect-timeout-ms", "5"), client);
        assertThatThrownBy(() -> transport.exchange(new byte[]{1})).isInstanceOf(JevTransportException.class)
                .extracting(t -> ((JevTransportException) t).reason()).isEqualTo(JevReason.TIMEOUT);
        assertThat(pending.isCancelled()).isTrue();
        verify(client, times(1)).sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
    }

    @Test void theClientsOwnTimeoutIsATimeoutNotAGenericFailure() {
        // With connect 250 ms under an exchange 750 ms the client's deadline always wins the race
        // against future.get(): before the typed reasons, every real timeout was mislabelled.
        var transport = new JevHttpTransport(JevRoutingTest.properties(),
                clientReturning(CompletableFuture.failedFuture(new HttpTimeoutException("request timed out"))));
        assertThatThrownBy(() -> transport.exchange(new byte[]{1})).isInstanceOf(JevTransportException.class)
                .extracting(t -> ((JevTransportException) t).reason()).isEqualTo(JevReason.TIMEOUT);
    }

    @Test void aConnectTimeoutIsAConnectionFailureWithNoCauseRetained() {
        var transport = new JevHttpTransport(JevRoutingTest.properties(),
                clientReturning(CompletableFuture.failedFuture(new HttpConnectTimeoutException("connect timed out"))));
        assertThatThrownBy(() -> transport.exchange(new byte[]{1})).isInstanceOf(JevTransportException.class)
                .extracting(t -> ((JevTransportException) t).reason()).isEqualTo(JevReason.CONNECT_FAILED);
        assertThatThrownBy(() -> transport.exchange(new byte[]{1})).hasNoCause();
    }

    @Test void callerInterruptionCancelsThePendingExchangeAndKeepsTheFlag() throws Exception {
        // Distinct from the deadline: nothing timed out, the REQUEST THREAD was cancelled. The
        // exchange must not outlive it, and the interruption must reach the caller intact.
        CompletableFuture<HttpResponse<byte[]>> pending = new CompletableFuture<>();
        var transport = new JevHttpTransport(JevRoutingTest.properties("timeout-ms", "5000", "connect-timeout-ms", "100"),
                clientReturning(pending));
        Thread.currentThread().interrupt();
        try {
            // future.get() consumes the flag and raises; the transport lets that propagate untouched
            // (the classifier re-asserts the flag - JevRoutingTest.interruptionSurvivesFallback).
            assertThatThrownBy(() -> transport.exchange(new byte[]{1})).isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted();   // leave no stray flag for the next test
        }
        assertThat(pending.isCancelled()).isTrue();
    }

    @Test void aCompletedExchangeIsNotCancelledAndReturnsStatusAndBody() throws Exception {
        @SuppressWarnings("unchecked") HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(new byte[]{7});
        var done = CompletableFuture.completedFuture(response);
        var transport = new JevHttpTransport(JevRoutingTest.properties(), clientReturning(done));
        var reply = transport.exchange(new byte[]{1});
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).containsExactly((byte) 7);
        assertThat(done.isCancelled()).isFalse();
    }
}
