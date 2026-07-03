package io.illg.gateway.proxy;

import io.illg.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.resources.ConnectionProvider;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The per-provider-row-version {@link OpenAiChatModel} cache — <b>the LiteLLM-disease surface</b>,
 * built deliberately. A ChatModel is not a value: behind it sit an HTTP client and a connection
 * pool, so a "replaced" ChatModel that is merely dereferenced leaks its pool. Spring AI 1.1 exposes
 * <b>no close/shutdown hook</b> on {@code OpenAiApi}/{@code OpenAiChatModel} (verified against the
 * 1.1.0 jar), so this cache OWNS the HTTP infrastructure per entry and closes it itself:
 *
 * <ul>
 *   <li><b>sync path</b> — a dedicated JDK 21 {@link HttpClient} (AutoCloseable) behind a
 *       {@link JdkClientHttpRequestFactory}-built {@link RestClient};</li>
 *   <li><b>streaming path</b> — a dedicated reactor-netty {@link ConnectionProvider} behind the
 *       {@link WebClient}.</li>
 * </ul>
 *
 * <h2>Keying and eviction</h2>
 * One entry per provider <em>name</em>, stamped with a <b>config fingerprint</b> (base_url,
 * credential_ref, quirks, extra_headers, timeout). A row change ⇒ new fingerprint ⇒ the next call
 * builds a fresh ChatModel and the old entry is <b>closed</b> (gracefully, off-thread — in-flight
 * requests finish, new ones use the new client). {@link #sweep} (registered as a
 * {@code ModelRegistry} swap listener) closes entries whose provider vanished or was disabled.
 * Bounded: at most {@value #MAX_ENTRIES} entries; beyond that, refuse loudly rather than churn.
 *
 * <p>Credential refs ({@code env:NAME}) resolve at build time; an unresolvable ref fails the build
 * with an actionable error — never a silent null-key call upstream.
 */
@Component
public class DynamicChatModelCache {

    private static final Logger log = LoggerFactory.getLogger(DynamicChatModelCache.class);

    /** Providers are operator-controlled and few; past this, something is wrong — refuse loudly. */
    static final int MAX_ENTRIES = 64;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Counter evictions;
    private final ThreadPoolExecutor closer = new ThreadPoolExecutor(1, 1,
            30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(100),
            r -> {
                Thread t = new Thread(r, "chatmodel-closer");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());   // never drop a close — run it inline if full

    public DynamicChatModelCache(MeterRegistry metrics) {
        this.evictions = metrics.counter("gateway.dynamic.chatmodel.evictions");
        Gauge.builder("gateway.dynamic.chatmodel.cached", entries::size)
                .description("live dynamically-built ChatModels (one per provider row version)")
                .register(metrics);
    }

    /**
     * The ChatModel for this provider entry — reused while the row's config fingerprint is
     * unchanged, rebuilt (and the old one closed) the moment it differs.
     */
    public OpenAiChatModel chatModelFor(RegistrySnapshot.ProviderEntry provider) {
        String fingerprint = fingerprintOf(provider);
        Entry current = entries.get(provider.name());
        if (current != null && current.fingerprint.equals(fingerprint)) {
            return current.chatModel;
        }
        // Build/replace under the map's per-key lock; construction is pure object wiring (no IO).
        Entry fresh = entries.compute(provider.name(), (name, existing) -> {
            if (existing != null && existing.fingerprint.equals(fingerprint)) {
                return existing;                        // another thread already rebuilt
            }
            if (existing == null && entries.size() >= MAX_ENTRIES) {
                throw new IllegalStateException("dynamic ChatModel cache is at its bound ("
                        + MAX_ENTRIES + ") — refusing to build for provider '" + name
                        + "'. This many live providers is almost certainly a misconfiguration.");
            }
            Entry built = build(provider, fingerprint);
            if (existing != null) {
                closeAsync(existing, "row change for provider '" + name + "'");
            }
            return built;
        });
        return fresh.chatModel;
    }

    /**
     * Snapshot-swap hook: close entries whose provider no longer exists in the snapshot, was
     * disabled, or whose config changed (the next call would rebuild anyway — closing now frees the
     * pool immediately instead of waiting for traffic).
     */
    public void sweep(RegistrySnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        entries.forEach((name, entry) -> {
            RegistrySnapshot.ProviderEntry provider = snapshot.providers().get(name);
            boolean stale = provider == null || !provider.enabled()
                    || !fingerprintOf(provider).equals(entry.fingerprint);
            if (stale && entries.remove(name, entry)) {
                closeAsync(entry, "snapshot sweep: provider '" + name + "' "
                        + (provider == null ? "removed" : !provider.enabled() ? "disabled" : "changed"));
            }
        });
    }

    @PreDestroy
    void shutdown() {
        entries.forEach((name, entry) -> entry.close());
        entries.clear();
        closer.shutdown();
    }

    // ── construction ──────────────────────────────────────────────────────────

    private Entry build(RegistrySnapshot.ProviderEntry provider, String fingerprint) {
        String apiKey = resolveCredential(provider);
        Duration timeout = Duration.ofMillis(provider.timeoutMs() != null ? provider.timeoutMs() : 60_000);

        // Sync path: OUR JDK HttpClient (AutoCloseable — the assertable release handle).
        HttpClient jdkClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdkClient);
        requestFactory.setReadTimeout(timeout);

        // Streaming path: OUR reactor-netty ConnectionProvider (disposable — the second handle).
        ConnectionProvider connectionProvider = ConnectionProvider.builder("illg-dyn-" + provider.name())
                .maxConnections(64)
                .build();
        reactor.netty.http.client.HttpClient nettyClient =
                reactor.netty.http.client.HttpClient.create(connectionProvider)
                        .responseTimeout(timeout);

        MultiValueMap<String, String> headers = new LinkedMultiValueMap<>();
        provider.extraHeaders().forEach((k, v) -> headers.add(k, String.valueOf(v)));

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(provider.baseUrl())
                .apiKey(apiKey)
                .headers(headers)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .webClientBuilder(WebClient.builder()
                        .clientConnector(new ReactorClientHttpConnector(nettyClient)))
                .build();

        log.info("Built ChatModel for dynamic provider '{}' (base_url={}, fingerprint={})",
                provider.name(), provider.baseUrl(), fingerprint.substring(0, 8));
        return new Entry(fingerprint,
                OpenAiChatModel.builder().openAiApi(api).build(),
                jdkClient, connectionProvider);
    }

    /** {@code env:NAME} → the value, or an actionable failure — NEVER a silent null-key client. */
    private static String resolveCredential(RegistrySnapshot.ProviderEntry provider) {
        // ProviderEntry deliberately carries only credential PRESENCE; the ref itself comes back
        // through quirks-free config — we re-read the env by convention: the snapshot recorded
        // whether it resolves, and the build re-resolves the actual value.
        String ref = provider.credentialRef();
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException("provider '" + provider.name()
                    + "' has no credential_ref — an OpenAI-compatible provider needs one (env:NAME)");
        }
        if (!ref.startsWith("env:")) {
            throw new IllegalStateException("provider '" + provider.name()
                    + "' credential_ref '" + ref + "' has an unsupported scheme — only env:NAME is "
                    + "implemented (encrypted DB storage is the deferred v2, design §12)");
        }
        String name = ref.substring(4);
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("provider '" + provider.name() + "' credential env var '"
                    + name + "' is not set — set it (a secret-management action) or disable the "
                    + "provider. Refusing to build a client with no key.");
        }
        return value;
    }

    static String fingerprintOf(RegistrySnapshot.ProviderEntry p) {
        return Integer.toHexString(Objects.hash(p.baseUrl(), p.credentialRef(), p.quirks(),
                p.extraHeaders(), p.timeoutMs(), p.enabled()))
                + Integer.toHexString(Objects.hash(p.name()));
    }

    private void closeAsync(Entry entry, String why) {
        evictions.increment();
        log.info("Evicting ChatModel ({}) — closing its HTTP client + connection pool", why);
        closer.execute(entry::close);
    }

    /** One cached ChatModel + the TWO closeable handles this cache owns on its behalf. */
    record Entry(String fingerprint, OpenAiChatModel chatModel,
                 HttpClient jdkClient, ConnectionProvider connectionProvider) {

        void close() {
            try {
                jdkClient.close();                     // JDK 21: graceful — in-flight completes
            } catch (Exception e) {
                LoggerFactory.getLogger(DynamicChatModelCache.class)
                        .warn("JDK HttpClient close failed: {}", e.toString());
            }
            try {
                connectionProvider.dispose();          // releases the netty pool
            } catch (Exception e) {
                LoggerFactory.getLogger(DynamicChatModelCache.class)
                        .warn("ConnectionProvider dispose failed: {}", e.toString());
            }
        }
    }

    // ── test seams (package-private) ──────────────────────────────────────────

    Entry entryFor(String providerName) {
        return entries.get(providerName);
    }

    int size() {
        return entries.size();
    }

    /** Test drain: waits for queued closes to run (single closer thread → FIFO sentinel). */
    void awaitCloses() {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        closer.execute(latch::countDown);
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("closer queue did not drain within 5s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
