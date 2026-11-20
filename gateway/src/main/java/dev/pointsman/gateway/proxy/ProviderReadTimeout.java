package dev.pointsman.gateway.proxy;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * The read timeout a code-backed adapter binds to ITS OWN synchronous send (successor of gb3, owner decision of 13 November
 * 2026: "make the built-in OpenAI synchronous client honor the configured provider read timeout, including an explicit
 * override"). The code-backed clients are built by Spring Boot's shared {@code RestClient.Builder}, which other components
 * use too; {@link ProviderReadTimeoutRequestFactory} applies the bound value only to a send made inside {@link #withSync} on
 * the calling thread, the same inert-unless-bound pattern as {@link DispatchHeader} and {@link NativeUsageCapture}.
 *
 * <p>Found live: with no timeout on that client, a provider that accepted a synchronous request and never answered held it
 * until the fixture was stopped (about 321 s in six runs), while a registry-row provider ended at its 60 s default.
 */
public final class ProviderReadTimeout {

    private static final ThreadLocal<Duration> BOUND = new ThreadLocal<>();

    private ProviderReadTimeout() {
    }

    /** Runs {@code call} with {@code timeout} bound to sends made on this thread; null binds nothing. */
    public static <T> T withSync(Duration timeout, Supplier<T> call) {
        if (timeout == null) {
            return call.get();
        }
        Duration previous = BOUND.get();
        BOUND.set(timeout);
        try {
            return call.get();
        } finally {
            if (previous == null) {
                BOUND.remove();
            } else {
                BOUND.set(previous);
            }
        }
    }

    /** Resolve once from the current registry snapshot; no row or unset override uses the configured default. */
    static Duration forProvider(dev.pointsman.gateway.registry.ModelRegistry registry, String provider,
                                long defaultTimeoutMs) {
        var snapshot = registry == null ? null : registry.snapshot();
        var providers = snapshot == null ? null : snapshot.providers();
        var row = providers == null ? null : providers.get(provider);
        long millis = row != null && row.timeoutMs() != null ? row.timeoutMs() : defaultTimeoutMs;
        if (millis <= 0) throw new IllegalArgumentException("Provider read timeout must be positive");
        return Duration.ofMillis(millis);
    }

    /** The timeout bound on this thread, or null. */
    public static Duration current() {
        return BOUND.get();
    }
}
