package dev.pointsman.gateway.proxy;

import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Phase B (physical-attempt accounting): the dispatch id on the wire, so a provider-side request log can be
 * joined to exactly one {@code provider_dispatches} row.
 *
 * <p>The router is the ONE place that decides whether an id is carried (the
 * {@code pointsman.usage.dispatch-header.enabled} setting): it wraps a sync send in {@link #withSync} and a
 * provider stream in {@link #withStream}. The client hooks below only ever write what they are handed, so the
 * same interceptor and filter can sit on shared builders (the policy client, guardrail transports) and add
 * nothing to their calls.
 *
 * <ul>
 *   <li>Sync: a ThreadLocal, set for the duration of one {@code provider.complete}. The send runs on the calling
 *       thread inside {@code Retry(CircuitBreaker(send))}, so every try carries its own id and the value is
 *       cleared even when the send throws.</li>
 *   <li>Streaming: the Reactor context, written on the provider's own {@code Flux} only, so nothing downstream
 *       of the send inherits it. Spring AI 1.1.8 keeps the context up to its {@code WebClient} exchange for
 *       the OpenAI, Anthropic and Ollama models (proven 2026-09-14).</li>
 * </ul>
 *
 * <p>The value is a random UUID with no tenant information. It replaces any value already present, so a row's
 * {@code extra_headers} cannot spoof it (B3 also reserves the name).
 */
public final class DispatchHeader {

    public static final String NAME = "X-Pointsman-Dispatch-Id";
    /** The Reactor context key a provider stream carries its id under (public for routing tests). */
    public static final String CONTEXT_KEY = "pointsman.dispatch-id";
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private DispatchHeader() {
    }

    /** Runs one sync send carrying {@code dispatchId}; a null id sends without the header. */
    public static <T> T withSync(UUID dispatchId, Supplier<T> send) {
        if (dispatchId == null) {
            return send.get();
        }
        String previous = CURRENT.get();
        CURRENT.set(dispatchId.toString());
        try {
            return send.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** The provider stream carrying {@code dispatchId}; a null id leaves it unchanged. */
    public static <T> Flux<T> withStream(UUID dispatchId, Flux<T> providerStream) {
        return dispatchId == null ? providerStream
                : providerStream.contextWrite(ctx -> ctx.put(CONTEXT_KEY, dispatchId.toString()));
    }

    /** The sync half, for every {@code RestClient} a provider sends through. */
    public static ClientHttpRequestInterceptor restInterceptor() {
        return (request, body, execution) -> {
            String id = CURRENT.get();
            if (id != null) {
                request.getHeaders().set(NAME, id);
            }
            return execution.execute(request, body);
        };
    }

    /** The streaming half, for every {@code WebClient} a provider streams through. */
    public static ExchangeFilterFunction webFilter() {
        return (request, next) -> Mono.deferContextual(ctx -> next.exchange(ctx.hasKey(CONTEXT_KEY)
                ? ClientRequest.from(request).headers(h -> h.set(NAME, ctx.<String>get(CONTEXT_KEY))).build()
                : request));
    }

    /** The id the current thread's sync send carries, or null (public for routing tests). */
    public static String currentSyncId() {
        return CURRENT.get();
    }
}
