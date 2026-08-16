package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ClientHttpRequestDecorator;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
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

    private final io.micrometer.observation.ObservationRegistry observations;
    private final java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
            observationConvention;

    /** Test convenience: metrics only, no observations (NOOP) — prod uses the autowired ctor. */
    public DynamicChatModelCache(MeterRegistry metrics) {
        this(metrics, io.micrometer.observation.ObservationRegistry.NOOP, java.util.Optional.empty());
    }

    /**
     * The PARITY ctor (Spring uses this one): dynamic ChatModels observe through the same
     * {@code ObservationRegistry} the autoconfigured code beans use, so row-backed providers emit
     * the same {@code gen_ai.*} token/latency observations — the audit after the retry find showed
     * the builder default is {@code NOOP}, which would have silently blinded every dashboard to
     * dynamic-provider traffic.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public DynamicChatModelCache(MeterRegistry metrics,
            io.micrometer.observation.ObservationRegistry observations,
            java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
                    observationConvention) {
        this.observations = observations;
        this.observationConvention = observationConvention;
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
        return ensureEntry(provider).chatModel();
    }

    /**
     * The live cache entry for this provider row — ChatModel plus its parsed {@link QuirkSet} —
     * built (and the predecessor closed) when the row's fingerprint changed. Package-private: the
     * generic adapter reads both; everyone else goes through {@link #chatModelFor}.
     */
    Entry ensureEntry(RegistrySnapshot.ProviderEntry provider) {
        String fingerprint = fingerprintOf(provider);
        Entry current = entries.get(provider.name());
        if (current != null && current.fingerprint.equals(fingerprint)) {
            return current;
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
        return fresh;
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
    public void shutdown() {
        entries.forEach((name, entry) -> entry.close());
        entries.clear();
        closer.shutdown();
    }

    // ── construction ──────────────────────────────────────────────────────────

    /** Shared parser for the developer-role wire rewrite — plain Jackson, no Spring config needed. */
    private static final ObjectMapper WIRE_MAPPER = new ObjectMapper();

    /**
     * ONE attempt — the same decision application.yml makes for the code-backed beans
     * ({@code spring.ai.retry.max-attempts: 1}): the gateway's Resilience4j layer + fallback chain
     * own ALL retry policy. Spring AI's default template (10 attempts, exponential backoff to
     * minutes) does not apply to hand-built ChatModels, so without this a failing row-backed
     * provider would stall chain-advance for minutes — the exact double-retry bug the yaml comment
     * warns about, reintroduced through the back door.
     */
    private static final org.springframework.retry.support.RetryTemplate NO_INNER_RETRY =
            org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build();

    private Entry build(RegistrySnapshot.ProviderEntry provider, String fingerprint) {
        // Quirks parse FIRST: a row with an unknown quirk key/value must refuse before any
        // infrastructure is built (closed-set contract — same failure surface as a bad credential).
        QuirkSet quirks = QuirkSet.parse(provider.quirks());
        String apiKey = resolveCredential(provider);
        Duration timeout = Duration.ofMillis(provider.timeoutMs() != null ? provider.timeoutMs() : 60_000);

        // Sync path: OUR JDK HttpClient (AutoCloseable — the assertable release handle).
        // Pinned to HTTP/1.1: the JDK default (HTTP_2 with h2c upgrade on plain http) dies with
        // RST_STREAM against Jetty-based stacks (found live against WireMock: every call failed
        // and the router silently failed over to the code provider). The OpenAI-compatible
        // ecosystem is HTTP/1.1-universal; negotiate-up is not worth a silent-fallback failure.
        HttpClient jdkClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdkClient);
        requestFactory.setReadTimeout(timeout);

        // Streaming path: OUR reactor-netty ConnectionProvider (disposable — the second handle).
        ConnectionProvider connectionProvider = ConnectionProvider.builder("pointsman-dyn-" + provider.name())
                .maxConnections(64)
                .build();
        reactor.netty.http.client.HttpClient nettyClient =
                reactor.netty.http.client.HttpClient.create(connectionProvider)
                        .responseTimeout(timeout);

        MultiValueMap<String, String> headers = new LinkedMultiValueMap<>();
        provider.extraHeaders().forEach((k, v) -> headers.add(k, String.valueOf(v)));

        RestClient.Builder restBuilder = RestClient.builder().requestFactory(requestFactory);
        WebClient.Builder webBuilder = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(nettyClient));
        if (quirks.reasoningField() == QuirkSet.ReasoningField.REASONING_CONTENT) {
            // Sync-path reasoning lives only on the wire (Spring AI 1.1.0 attaches it to metadata
            // for streaming only) — buffer + lift it; the adapter decides drop vs pass-through.
            restBuilder.requestInterceptor((request, body, execution) ->
                    ReasoningWireCapture.capture(execution.execute(request, body), WIRE_MAPPER));
        }
        if (quirks.systemRole() == QuirkSet.SystemRole.DEVELOPER) {
            // The one WIRE-level quirk: Spring AI's Role enum has no DEVELOPER and hardcodes
            // SystemMessage → "system", so the rename happens on the outbound body — sync
            // interceptor + streaming filter, both delegating to the same pure transform.
            restBuilder.requestInterceptor((request, body, execution) -> execution.execute(request,
                    QuirkTransforms.renameSystemRolesTo(body, "developer", WIRE_MAPPER)));
            webBuilder.filter(developerRenameFilter());
        }

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(provider.baseUrl())
                .apiKey(apiKey)
                .headers(headers)
                .restClientBuilder(restBuilder)
                .webClientBuilder(webBuilder)
                .build();

        log.info("Built ChatModel for dynamic provider '{}' (base_url={}, fingerprint={})",
                provider.name(), provider.baseUrl(), fingerprint.substring(0, 8));
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(api)
                .retryTemplate(NO_INNER_RETRY)
                .observationRegistry(observations)
                .build();
        observationConvention.ifPresent(chatModel::setObservationConvention);
        return new Entry(fingerprint, chatModel, jdkClient, connectionProvider, quirks);
    }

    /**
     * Streaming twin of the developer-role request interceptor: buffers the outbound body (chat
     * requests are small), applies the same rename, forwards. Content-Length is re-set to the
     * transformed size before the headers commit.
     */
    private static ExchangeFilterFunction developerRenameFilter() {
        return (request, next) -> next.exchange(ClientRequest.from(request)
                .body((outputMessage, context) -> request.body().insert(
                        new ClientHttpRequestDecorator(outputMessage) {
                            @Override
                            public Mono<Void> writeWith(
                                    org.reactivestreams.Publisher<? extends DataBuffer> body) {
                                return DataBufferUtils.join(body).flatMap(joined -> {
                                    byte[] bytes = new byte[joined.readableByteCount()];
                                    joined.read(bytes);
                                    DataBufferUtils.release(joined);
                                    byte[] renamed = QuirkTransforms.renameSystemRolesTo(
                                            bytes, "developer", WIRE_MAPPER);
                                    if (getHeaders().getContentLength() >= 0) {
                                        getHeaders().setContentLength(renamed.length);
                                    }
                                    return super.writeWith(Mono.just(
                                            bufferFactory().wrap(renamed)));
                                });
                            }
                        }, context))
                .build());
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

    /** One cached ChatModel, its parsed quirks, + the TWO closeable handles this cache owns. */
    public record Entry(String fingerprint, OpenAiChatModel chatModel,
                 HttpClient jdkClient, ConnectionProvider connectionProvider, QuirkSet quirks) {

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

    // ── observability seams (tests + cross-package propagation proofs) ───────

    public Entry entryFor(String providerName) {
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
