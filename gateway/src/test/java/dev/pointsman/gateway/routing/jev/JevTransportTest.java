package dev.pointsman.gateway.routing.jev;

import org.junit.jupiter.api.Test;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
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
    }
    @Test void bodyFailureCannotBecomePartialSuccessfulReply() {
        var b = new JevHttpTransport.BoundedBody(3);b.onSubscribe(mock(Flow.Subscription.class));
        b.onNext(List.of(ByteBuffer.wrap(new byte[]{1})));b.onError(new IllegalStateException());b.onComplete();
        assertThat(b.getBody().toCompletableFuture()).isCompletedExceptionally();
    }
    @Test void wholeExchangeDeadlineCancelsUnfinishedResponse() {
        HttpClient client = mock(HttpClient.class);
        CompletableFuture<HttpResponse<byte[]>> pending = new CompletableFuture<>();
        when(client.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenReturn(pending);
        var transport = new JevHttpTransport(JevRoutingTest.properties("timeout-ms", "10", "connect-timeout-ms", "5"), client);
        assertThatThrownBy(() -> transport.exchange(new byte[]{1})).isInstanceOf(TimeoutException.class);
        assertThat(pending.isCancelled()).isTrue();
        verify(client, times(1)).sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any());
    }
}
