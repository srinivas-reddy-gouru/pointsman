package dev.pointsman.gateway.guardrail;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * GR-4 — the production {@link ExternalCallTransport}: RestClient over
 * {@link SimpleClientHttpRequestFactory} with connect+read timeouts at the socket level (the
 * {@code CacheContextClient} idiom — a read timeout ABORTS the read; nothing is awaited on exit,
 * so the timeout bounds the caller including the throw path by construction).
 *
 * <p>The factory's timeouts are per-client, but {@code timeout-ms} is LIVE-editable — so the client
 * is cached per effective timeout. Concurrency (the axis says don't eyeball it): the holder is an
 * immutable {@code (timeoutMs, client)} record behind a {@code volatile} — safe publication means a
 * reader sees a WHOLE client or the previous whole client, never a half-built one — and the rebuild
 * is double-checked {@code synchronized}, so a stampede of first-observers on one timeout change
 * collapses to ONE construction (the volatile fast path stays lock-free for the steady state).
 *
 * <p>Error hygiene (the transport contract): non-2xx and I/O failures throw with CLASS-NAME-ONLY
 * detail — the response body and the credential never enter an exception message.
 */
@Component
public class RestClientTransport implements ExternalCallTransport {

    private record CachedClient(int timeoutMs, RestClient client) { }

    /** The builder seam: production constructs real clients; the stampede pin injects a counting
     *  fake ({@code ConcurrencyHarness}-raced) so collapsed-to-one is ASSERTED, not reputed. */
    private final java.util.function.IntFunction<RestClient> clientBuilder;

    private volatile CachedClient cached;

    public RestClientTransport() {
        this(RestClientTransport::realClient);
    }

    RestClientTransport(java.util.function.IntFunction<RestClient> clientBuilder) {
        this.clientBuilder = clientBuilder;
    }

    private static RestClient realClient(int timeoutMs) {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Duration.ofMillis(timeoutMs));
        rf.setReadTimeout(Duration.ofMillis(timeoutMs));
        return RestClient.builder().requestFactory(rf).build();
    }

    @Override
    public String post(String url, String authHeaderName, String authHeaderValue, String jsonBody, int timeoutMs) {
        RestClient client = clientFor(timeoutMs);
        try {
            var spec = client.post().uri(url).contentType(MediaType.APPLICATION_JSON).body(jsonBody);
            if (authHeaderName != null && !authHeaderName.isBlank()
                    && authHeaderValue != null && !authHeaderValue.isBlank()) {
                spec = spec.header(authHeaderName, authHeaderValue);
            }
            return spec.retrieve().body(String.class);
        } catch (RuntimeException e) {
            // class-name-only: the cause may carry the response body (RestClientResponseException
            // does) or echo request details — neither may travel further than this frame.
            throw new IllegalStateException("external call failed: " + e.getClass().getSimpleName());
        }
    }

    RestClient clientFor(int timeoutMs) {              // package-private: the stampede pin races it
        CachedClient c = cached;                       // volatile fast path — lock-free steady state
        if (c != null && c.timeoutMs() == timeoutMs) {
            return c.client();
        }
        synchronized (this) {                          // double-checked: one builder per change
            c = cached;
            if (c == null || c.timeoutMs() != timeoutMs) {
                c = new CachedClient(timeoutMs, clientBuilder.apply(timeoutMs));
                cached = c;
            }
            return c.client();
        }
    }
}
