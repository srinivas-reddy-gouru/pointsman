package dev.pointsman.gateway.routing.jev;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** No retries or redirects; deadline covers connection, headers AND response body. */
public final class JevHttpTransport implements JevTransport {
    private final HttpClient client;
    private final JevProperties properties;

    public JevHttpTransport(JevProperties properties) {
        this(properties, HttpClient.newBuilder().connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build());
    }

    JevHttpTransport(JevProperties properties, HttpClient client) {
        this.properties = properties;
        this.client = client;
    }

    @Override public Reply exchange(byte[] request) throws Exception {
        HttpRequest http = HttpRequest.newBuilder(properties.endpoint())
                .timeout(Duration.ofMillis(properties.timeoutMs()))
                .header("Authorization", "Bearer " + properties.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(request)).build();
        CompletableFuture<HttpResponse<byte[]>> future = client.sendAsync(http,
                ignored -> new BoundedBody(properties.maxResponseBytes()));
        try {
            HttpResponse<byte[]> response = future.get(properties.timeoutMs(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.body());
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    @Override public void close() { client.shutdownNow(); }

    static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximum;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(int maximum) { this.maximum = maximum; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) { subscription.cancel(); return; }
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) return;
            for (ByteBuffer item : items) {
                if (item.remaining() > maximum - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IllegalArgumentException("Jev response size exceeded"));
                    return;
                }
                while (item.hasRemaining()) bytes.write(item.get());
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
