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
 * One entry per <em>(provider, provider-credential)</em> pair since Arc G, stamped with a
 * <b>config fingerprint</b> (base_url, that member's credential_ref, quirks, extra_headers,
 * timeout). Keyed by provider NAME alone, two keys on one provider would fight over one slot and
 * rebuild the client on every alternation, closing a live connection pool and building a fresh one
 * per request - worse than having one key at all. A row change ⇒ new fingerprint ⇒ the next call
 * builds a fresh ChatModel and the old entry is <b>closed</b> (gracefully, off-thread — in-flight
 * requests finish, new ones use the new client). {@link #sweep} (registered as a
 * {@code ModelRegistry} swap listener) closes entries whose provider vanished or was disabled.
 * Bounded: configurable, default {@value #MAX_ENTRIES} entries; beyond that, refuse loudly rather than churn.
 *
 * <p>Credential refs ({@code env:NAME}) resolve at build time; an unresolvable ref fails the build
 * with an actionable error — never a silent null-key call upstream.
 */
@Component
public class DynamicChatModelCache {

    private static final Logger log = LoggerFactory.getLogger(DynamicChatModelCache.class);

    /** Providers are operator-controlled and few; past this, something is wrong — refuse loudly. */
    static final int MAX_ENTRIES = 64;

    /** Shipped values of the two outbound timeouts; the wired constructor reads them from
     *  {@code pointsman.providers.default-timeout-ms} / {@code connect-timeout-ms} (lifted from
     *  literals on 2026-09-02, defaults unchanged). */
    static final long DEFAULT_READ_TIMEOUT_MS = 60_000L;
    static final long DEFAULT_CONNECT_TIMEOUT_MS = 10_000L;

    /** The read timeout for a provider row that declares none. A row's own {@code timeout_ms}
     *  always wins; this is only the fallback, and the same one for every provider. */
    private final long defaultTimeoutMs;
    /** TCP connect timeout for the sync (JDK) client. The streaming client's connect budget is
     *  the intake's first-chunk timeout, a different setting. */
    private final long connectTimeoutMs;
    private final int maxEntries;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Counter evictions;
    private final ThreadPoolExecutor closer;

    private final io.micrometer.observation.ObservationRegistry observations;
    private final java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
            observationConvention;

    /** Test convenience: metrics only, no observations (NOOP) — prod uses the autowired ctor. */
    public DynamicChatModelCache(MeterRegistry metrics) {
        this(metrics, io.micrometer.observation.ObservationRegistry.NOOP, java.util.Optional.empty(), 256,
                DEFAULT_READ_TIMEOUT_MS, DEFAULT_CONNECT_TIMEOUT_MS);
    }

    /** Pre-derivation arity (existing constructions): the streaming pool sized as if the intake
     *  ceiling were at its default. */
    public DynamicChatModelCache(MeterRegistry metrics,
            io.micrometer.observation.ObservationRegistry observations,
            java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
                    observationConvention) {
        this(metrics, observations, observationConvention, 256, DEFAULT_READ_TIMEOUT_MS, DEFAULT_CONNECT_TIMEOUT_MS);
    }

    /**
     * THE STREAMING POOL IS BOUNDED BY THE THING IT MUST COVER. Each entry's reactor-netty pool
     * used to allow 64 connections, a number unrelated to anything: the intake filter admits
     * {@code pointsman.intake.max-in-flight} requests (256 by default) and every one of them can
     * be a stream to the same provider. Run live with a provider that answered after eight
     * seconds: 64 of 70 concurrent streams were served, the rest waited for a slot and hit the
     * ten-second first-chunk timeout, were classified as stalls, and failed through the ladder -
     * an error the caller sees, not latency; at 200, the eight beyond the pool plus its pending
     * queue failed immediately with a pool-acquire rejection. The bound-not-derived-from-what-
     * it-covers shape the session-affinity sizing warns about, in the outbound client.
     *
     * <p>The relationship, ruled: the pool is the intake ceiling. It is an upper bound, not an
     * expectation - a single provider rarely faces all of intake - but a pool is lazy (a
     * connection costs nothing until it is opened) and the sync client beside it has no bound
     * at all, so a streaming bound smaller than intake can only ever be the tighter limit for
     * no reason. Pending acquires are sized the same, so a burst at the boundary queues rather
     * than fails; the first-chunk timeout still caps how long anything waits. With credential
     * pools an entry is one (provider, member) pair, so a two-key provider can hold twice
     * intake open - over-provisioned in the idle direction, never under.
     */
    private final int streamingPoolSize;

    /**
     * The PARITY ctor (Spring uses this one): dynamic ChatModels observe through the same
     * {@code ObservationRegistry} the autoconfigured code beans use, so row-backed providers emit
     * the same {@code gen_ai.*} token/latency observations — the audit after the retry find showed
     * the builder default is {@code NOOP}, which would have silently blinded every dashboard to
     * dynamic-provider traffic.
     */
    /** Test seam: the pool derivation alone, outbound timeouts at their shipped values. */
    public DynamicChatModelCache(MeterRegistry metrics,
            io.micrometer.observation.ObservationRegistry observations,
            java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
                    observationConvention,
            int intakeMaxInFlight) {
        this(metrics, observations, observationConvention, intakeMaxInFlight,
                DEFAULT_READ_TIMEOUT_MS, DEFAULT_CONNECT_TIMEOUT_MS);
    }

    public DynamicChatModelCache(MeterRegistry metrics,
            io.micrometer.observation.ObservationRegistry observations,
            java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention> convention,
            int intakeMaxInFlight, long defaultTimeoutMs, long connectTimeoutMs) {
        this(metrics, observations, convention, intakeMaxInFlight, defaultTimeoutMs, connectTimeoutMs, MAX_ENTRIES, 100);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DynamicChatModelCache(MeterRegistry metrics,
            io.micrometer.observation.ObservationRegistry observations,
            java.util.Optional<org.springframework.ai.chat.observation.ChatModelObservationConvention>
                    observationConvention,
            @org.springframework.beans.factory.annotation.Value("${pointsman.intake.max-in-flight:256}")
            int intakeMaxInFlight,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.default-timeout-ms:60000}")
            long defaultTimeoutMs,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.connect-timeout-ms:10000}")
            long connectTimeoutMs,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.model-cache-max-entries:64}") int maxEntries,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.close-queue-capacity:100}") int closeQueueCapacity) {
        if (closeQueueCapacity < 1) throw new IllegalArgumentException("pointsman.providers.close-queue-capacity must be positive");
        if (maxEntries < 1) throw new IllegalArgumentException("pointsman.providers.model-cache-max-entries must be positive");
        this.maxEntries = maxEntries;
        this.streamingPoolSize = Math.max(1, intakeMaxInFlight);
        if (defaultTimeoutMs < 1 || connectTimeoutMs < 1) {
            throw new IllegalArgumentException("pointsman.providers.default-timeout-ms and "
                    + "connect-timeout-ms must be positive, were " + defaultTimeoutMs + " / " + connectTimeoutMs);
        }
        this.defaultTimeoutMs = defaultTimeoutMs;
        this.closer = new ThreadPoolExecutor(1, 1,
            30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(closeQueueCapacity),
            r -> {
                Thread t = new Thread(r, "chatmodel-closer");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());   // never drop a close — run it inline if full
        this.connectTimeoutMs = connectTimeoutMs;
        this.observations = observations;
        this.observationConvention = observationConvention;
        this.evictions = metrics.counter("gateway.dynamic.chatmodel.evictions");
        Gauge.builder("gateway.dynamic.chatmodel.cached", entries::size)
                .description("live dynamically-built ChatModels (one per provider-credential row version)")
                .register(metrics);
    }

    /**
     * The ChatModel for this provider entry — reused while the row's config fingerprint is
     * unchanged, rebuilt (and the old one closed) the moment it differs.
     */
    public OpenAiChatModel chatModelFor(RegistrySnapshot.ProviderEntry provider) {
        return ensureEntry(provider).chatModel();
    }

    /** The ChatModel built from ONE pool member's key (Arc G). */
    public OpenAiChatModel chatModelFor(RegistrySnapshot.ProviderEntry provider,
                                        RegistrySnapshot.ProviderCredential credential) {
        return ensureEntry(provider, credential).chatModel();
    }

    /**
     * The cache key. The member's STABLE id, not its label - a label is operator-renameable and a
     * rename must not silently orphan a live client and its connection pool.
     */
    private static String keyOf(RegistrySnapshot.ProviderEntry provider,
                               RegistrySnapshot.ProviderCredential credential) {
        return provider.name() + "#" + credential.id();
    }



    /**
     * The live cache entry for this provider row — ChatModel plus its parsed {@link QuirkSet} —
     * built (and the predecessor closed) when the row's fingerprint changed. Package-private: the
     * generic adapter reads both; everyone else goes through {@link #chatModelFor}.
     */
    Entry ensureEntry(RegistrySnapshot.ProviderEntry provider) {
        // Arc G: the pre-pool call site. A pool of one resolves to that one member, so this is
        // byte-identical to what it always did; a larger pool resolves to the FIRST member, which
        // is the primary. Selecting BETWEEN members is phase 3's job and belongs to a component
        // that can see cooldowns and headroom, not to a cache.
        java.util.List<RegistrySnapshot.ProviderCredential> pool = provider.providerCredentials();
        if (pool.isEmpty()) {
            // A provider whose credential lives outside the registry (the code-backed vendors) or
            // one with no credential_ref at all. Compose the pool-of-one the old key implied, so
            // the failure surface stays resolveCredential's actionable message rather than an NPE.
            return ensureEntry(provider, RegistrySnapshot.ProviderCredential.primary(
                    null, provider.credentialRef(), provider.credentialPresent()));
        }
        return ensureEntry(provider, pool.get(0));
    }

    Entry ensureEntry(RegistrySnapshot.ProviderEntry provider,
                      RegistrySnapshot.ProviderCredential credential) {
        String fingerprint = fingerprintOf(provider, credential);
        String key = keyOf(provider, credential);
        Entry current = entries.get(key);
        if (current != null && current.fingerprint.equals(fingerprint)) {
            return current;
        }
        // Build/replace under the map's per-key lock; construction is pure object wiring (no IO).
        Entry fresh = entries.compute(key, (k, existing) -> {
            if (existing != null && existing.fingerprint.equals(fingerprint)) {
                return existing;                        // another thread already rebuilt
            }
            if (existing == null && entries.size() >= maxEntries) {
                throw new IllegalStateException("dynamic ChatModel cache is at its bound ("
                        + maxEntries + ") - refusing to build for '" + k
                        + "'. Each entry owns an HTTP client and a connection pool, and the bound "
                        + "counts (provider, credential) pairs since provider pools - this many "
                        + "live pairs is almost certainly a misconfiguration.");
            }
            Entry built = build(provider, credential, fingerprint);
            if (existing != null) {
                closeAsync(existing, "row change for '" + k + "'");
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
        entries.forEach((key, entry) -> {
            // Arc G: the key is provider#credentialId, so BOTH halves have to be looked up. Left
            // as a bare providers().get(key) this would find nothing for every entry and close the
            // whole cache on every snapshot swap - the sweep turning into a stampede.
            int cut = key.lastIndexOf('#');
            String providerName = cut < 0 ? key : key.substring(0, cut);
            String credentialId = cut < 0 ? null : key.substring(cut + 1);
            RegistrySnapshot.ProviderEntry provider = snapshot.providers().get(providerName);
            RegistrySnapshot.ProviderCredential member = provider == null ? null
                    : provider.providerCredentials().stream()
                            .filter(c -> c.id() != null && c.id().toString().equals(credentialId))
                            .findFirst().orElse(null);

            String why;
            if (provider == null) {
                why = "provider removed";
            } else if (!provider.enabled()) {
                why = "provider disabled";
            } else if (member == null && credentialId != null) {
                // The member's row was deleted or the operator switched it off. Its client and
                // connection pool are now unreachable by any future call, so close them here
                // rather than leaving a pool held open by a credential nobody can select.
                why = "credential removed";
            } else if (!fingerprintOf(provider, member).equals(entry.fingerprint)) {
                why = "config changed";
            } else {
                return;
            }
            if (entries.remove(key, entry)) {
                closeAsync(entry, "snapshot sweep: '" + key + "' " + why);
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

    /** A 3xx from an upstream is an error answer (never followed, never a completion). */
    static org.springframework.http.client.ClientHttpResponse refuseRedirect(
            org.springframework.http.client.ClientHttpResponse response) throws java.io.IOException {
        if (response.getStatusCode().is3xxRedirection()) {
            int status = response.getStatusCode().value();
            org.springframework.http.HttpHeaders headers = response.getHeaders();
            response.close();
            throw redirectError(status, headers);
        }
        return response;
    }

    static org.springframework.web.client.RestClientResponseException redirectError(int status,
            org.springframework.http.HttpHeaders headers) {
        // the Location is the upstream's text: it is not echoed (the log and client paths summarize statuses only)
        return new org.springframework.web.client.RestClientResponseException(
                "upstream answered " + status + " (redirect not followed)", status, "redirect", null, null, null);
    }

    private Entry build(RegistrySnapshot.ProviderEntry provider,
                        RegistrySnapshot.ProviderCredential credential, String fingerprint) {
        // Quirks parse FIRST: a row with an unknown quirk key/value must refuse before any
        // infrastructure is built (closed-set contract — same failure surface as a bad credential).
        QuirkSet quirks = QuirkSet.parse(provider.quirks());
        // Q10.09: a row stored before the destination rule existed (or written behind the API) is judged here too; a
        // refusal is an unbuildable adapter - typed, NOT_SENT, chain-advancing - never a call to that address.
        dev.pointsman.gateway.registry.EgressPolicy.requireActivationIfActive(provider.baseUrl());
        String apiKey = resolveCredential(provider, credential);
        Duration timeout = readTimeoutFor(provider);

        // Sync path: OUR JDK HttpClient (AutoCloseable — the assertable release handle).
        // Pinned to HTTP/1.1: the JDK default (HTTP_2 with h2c upgrade on plain http) dies with
        // RST_STREAM against Jetty-based stacks (found live against WireMock: every call failed
        // and the router silently failed over to the code provider). The OpenAI-compatible
        // ecosystem is HTTP/1.1-universal; negotiate-up is not worth a silent-fallback failure.
        HttpClient jdkClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(jdkClient);
        requestFactory.setReadTimeout(timeout);

        // Streaming path: OUR reactor-netty ConnectionProvider (disposable — the second handle).
        // Bounded by the intake ceiling - the field's javadoc carries the ruling and the run.
        ConnectionProvider connectionProvider = ConnectionProvider.builder("pointsman-dyn-" + provider.name())
                .maxConnections(streamingPoolSize)
                .pendingAcquireMaxCount(streamingPoolSize)
                .build();
        reactor.netty.http.client.HttpClient nettyClient =
                reactor.netty.http.client.HttpClient.create(connectionProvider)
                        .responseTimeout(timeout);

        MultiValueMap<String, String> headers = new LinkedMultiValueMap<>();
        provider.extraHeaders().forEach((k, v) -> headers.add(k, String.valueOf(v)));

        RestClient.Builder restBuilder = RestClient.builder().requestFactory(requestFactory)
                // Q10.09 (batch 55): the clients never follow a redirect, and a 3xx must not then read as success. Spring
                // AI's error handler flags only 4xx/5xx, so an empty-bodied 302 became an empty "completion", served
                // and settled. A 3xx is now an upstream error, typed by the strategies like any unexpected status.
                .requestInterceptor((request, body, execution) -> refuseRedirect(execution.execute(request, body)))
                // A 429 keeps its headers on the way to the strategy (the provider's Retry-After
                // is read there); installed here BY NAME rather than inherited from the Boot
                // builders, which these hand-built clients never see.
                .requestInterceptor(UpstreamRateLimitCapture.restInterceptor())
                // Phase B: the dispatch id, installed BY NAME for the same reason. It replaces any value a row's
                // extra_headers set as a default header.
                .requestInterceptor(DispatchHeader.restInterceptor())
                // Native usage trust (20 Oct 2026): reads the raw usage before the SDK drops what can contradict it.
                // Inert unless the adapter bound a capture for this send (OpenAiCompatibleProvider).
                .requestInterceptor(NativeUsageCapture.restInterceptor());
        WebClient.Builder webBuilder = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(nettyClient))
                .filter((request, next) -> next.exchange(request).flatMap(response -> response.statusCode().is3xxRedirection()
                        ? response.releaseBody().then(reactor.core.publisher.Mono.error(redirectError(
                                response.statusCode().value(), response.headers().asHttpHeaders())))
                        : reactor.core.publisher.Mono.just(response)))
                .filter(UpstreamRateLimitCapture.webFilter())
                .filter(DispatchHeader.webFilter())
                .filter(NativeUsageCapture.webFilter());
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
                // KI-12: the builder's own default options carry temperature 0.7, which every request without a
                // temperature inherited - a value no caller sent, refused outright by models that accept only their
                // default (gpt-5-nano). Empty defaults: an omitted temperature stays omitted on the wire and the
                // provider applies its own default. Every request sets its model; a row's temperatureClamp quirk
                // still sets a single-valued temperature deliberately (QuirkTransforms.clampTemperature).
                .defaultOptions(org.springframework.ai.openai.OpenAiChatOptions.builder().build())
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

    /**
     * {@code env:NAME} → the value, or an actionable failure — NEVER a silent null-key client.
     *
     * <p>Arc G: the ref comes from the POOL MEMBER rather than the provider row, and that is the
     * only thing pools change here. The chain is otherwise identical - the snapshot records only
     * PRESENCE, the value is re-read from the environment at build time and never stored, and an
     * unresolvable ref refuses loudly. Pools must not weaken that, so a member's ref is validated
     * by the same scheme check the primary's is.
     */
    private static String resolveCredential(RegistrySnapshot.ProviderEntry provider,
                                            RegistrySnapshot.ProviderCredential credential) {
        String ref = credential == null ? null : credential.ref();
        String who = credential == null || credential.isPrimary()
                ? "provider '" + provider.name() + "'"
                : "provider '" + provider.name() + "' credential '" + credential.label() + "'";
        if (ref == null || ref.isBlank()) {
            throw new IllegalStateException(who
                    + " has no credential_ref - an OpenAI-compatible provider needs one (env:NAME)");
        }
        if (!ref.startsWith("env:")) {
            throw new IllegalStateException(who
                    + " credential_ref '" + ref + "' has an unsupported scheme - only env:NAME is "
                    + "implemented (encrypted DB storage is the deferred v2, design §12)");
        }
        String name = ref.substring(4);
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(who + " credential env var '"
                    + name + "' is not set - set it (a secret-management action) or disable the "
                    + "credential. Refusing to build a client with no key.");
        }
        return value;
    }

    /** The pre-pool fingerprint - the provider's own credential_ref. Kept because
     *  {@link #sweep} and the admin probe both fingerprint a ROW rather than a member. */
    static String fingerprintOf(RegistrySnapshot.ProviderEntry p) {
        return fingerprintOf(p, RegistrySnapshot.ProviderCredential.primary(
                null, p.credentialRef(), p.credentialPresent()));
    }

    /** Arc G: the member's ref is what the client is built from, so it is what the fingerprint
     *  must stamp - two members of one provider differ in exactly this and nothing else. */
    static String fingerprintOf(RegistrySnapshot.ProviderEntry p,
                                RegistrySnapshot.ProviderCredential credential) {
        return Integer.toHexString(Objects.hash(p.baseUrl(),
                credential == null ? p.credentialRef() : credential.ref(), p.quirks(),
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

    /**
     * The live entry for a provider, by NAME. Arc G keys entries by (provider, credential), so
     * this returns ONE entry belonging to that provider - whichever the {@link ConcurrentHashMap}
     * entry set yields first, an arbitrary member rather than the primary. For a pool of one it
     * is the only one, which is what every pre-pool caller means. A pool-aware caller passes the
     * member.
     */
    public Entry entryFor(String providerName) {
        return entries.entrySet().stream()
                .filter(e -> e.getKey().equals(providerName)
                        || e.getKey().startsWith(providerName + "#"))
                .map(java.util.Map.Entry::getValue)
                .findFirst().orElse(null);
    }

    /** The live entry for one pool member, or null. */
    public Entry entryFor(String providerName, java.util.UUID credentialId) {
        return entries.get(providerName + "#" + credentialId);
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

    /** The per-entry streaming pool bound as built: the intake ceiling, exposed so the pin can
     *  hold the relationship. */
    public int streamingPoolSize() {
        return streamingPoolSize;
    }

    /** The read timeout {@link #build} applies to {@code provider}: its own row value, else the
     *  configured default. Package-visible so the fallback is pinned rather than believed. */
    java.time.Duration readTimeoutFor(RegistrySnapshot.ProviderEntry provider) {
        return java.time.Duration.ofMillis(provider.timeoutMs() != null ? provider.timeoutMs() : defaultTimeoutMs);
    }

    public long defaultTimeoutMs() {
        return defaultTimeoutMs;
    }

    public long connectTimeoutMs() {
        return connectTimeoutMs;
    }
}
