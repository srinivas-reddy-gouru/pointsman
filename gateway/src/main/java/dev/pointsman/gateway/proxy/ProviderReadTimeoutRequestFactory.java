package dev.pointsman.gateway.proxy;

import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The request factory installed on Spring Boot's shared {@code RestClient.Builder}. A send with no
 * {@link ProviderReadTimeout} bound goes to {@code delegate}, the factory Boot itself would have used, unchanged. A send
 * with one bound goes to a JDK HTTP/1.1 client with that read timeout and the configured connect timeout: the same client
 * construction the registry-row providers use in {@link DynamicChatModelCache}, whose 60 s default was observed to end a
 * silent provider at 60.0 s. One JDK client is shared; one factory per distinct timeout value is cached.
 */
public final class ProviderReadTimeoutRequestFactory implements ClientHttpRequestFactory {

    private final ClientHttpRequestFactory delegate;
    private final HttpClient bounded;
    private final ConcurrentMap<Duration, JdkClientHttpRequestFactory> byTimeout = new ConcurrentHashMap<>();

    public ProviderReadTimeoutRequestFactory(ClientHttpRequestFactory delegate, long connectTimeoutMs) {
        this.delegate = delegate;
        this.bounded = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
    }

    @Override
    public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
        Duration timeout = ProviderReadTimeout.current();
        if (timeout == null) {
            return delegate.createRequest(uri, httpMethod);
        }
        return byTimeout.computeIfAbsent(timeout, t -> {
            JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(bounded);
            f.setReadTimeout(t);
            return f;
        }).createRequest(uri, httpMethod);
    }

    ClientHttpRequestFactory delegate() {
        return delegate;
    }
}
