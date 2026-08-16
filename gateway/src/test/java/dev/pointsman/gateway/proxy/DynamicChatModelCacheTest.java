package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatModel;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * The checkpoint-2 proofs — the LiteLLM-disease surface, tested the only way that catches it.
 * Spring AI exposes no close hook on ChatModel/OpenAiApi, so the cache owns a JDK
 * {@link java.net.http.HttpClient} and a reactor-netty ConnectionProvider per entry; these tests
 * assert the ACTUAL terminal states of those handles after eviction — released, not merely
 * dereferenced-and-left-for-GC (the leak a green suite misses and a soak finds three weeks later).
 *
 * <p>No network: ChatModel construction is pure object wiring; nothing here issues a request.
 * The credential ref used is {@code env:HOME} — an env var guaranteed present — because the ref
 * must RESOLVE for a build to proceed (that rule has its own test).
 */
class DynamicChatModelCacheTest {

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());

    @AfterEach
    void shutdown() {
        cache.shutdown();
    }

    // ── Proof (a): a row change produces a NEW ChatModel and the old one is evicted ──

    @Test
    void aProviderRowChangeProducesANewChatModelAndEvictsTheOld() {
        OpenAiChatModel v1 = cache.chatModelFor(entry("vendor-a", "http://localhost:9/v1", 30_000));
        DynamicChatModelCache.Entry firstEntry = cache.entryFor("vendor-a");

        // The same fingerprint reuses — no churn on unchanged rows.
        assertThat(cache.chatModelFor(entry("vendor-a", "http://localhost:9/v1", 30_000))).isSameAs(v1);

        // A changed row (new base_url) → a NEW ChatModel; the old entry is gone from the cache.
        OpenAiChatModel v2 = cache.chatModelFor(entry("vendor-a", "http://localhost:9/v2", 30_000));
        assertThat(v2).isNotSameAs(v1);
        assertThat(cache.entryFor("vendor-a")).isNotSameAs(firstEntry);
        assertThat(cache.size()).isEqualTo(1);
    }

    // ── Proof (b): N row changes never grow the cache — bounded by construction ──

    @Test
    void fiftyConfigVersionsKeepExactlyOneLiveEntryPerProvider() {
        for (int version = 0; version < 50; version++) {
            cache.chatModelFor(entry("vendor-b", "http://localhost:9/v" + version, 30_000));
            assertThat(cache.size()).isEqualTo(1);   // never two generations live at once
        }
        cache.awaitCloses();
        assertThat(cache.size()).isEqualTo(1);
    }

    // ── Proof (c): the evicted entry's HTTP infrastructure is ACTUALLY RELEASED ──

    /**
     * The netty pool is LAZY: with zero connections ever opened, {@code isDisposed()} is vacuously
     * {@code true} from birth — asserting it after eviction would pass even if we never disposed
     * anything. So this test earns the assertion: it opens ONE real loopback connection through the
     * entry's own {@link reactor.netty.resources.ConnectionProvider} (an in-JVM server — no real
     * network), proving {@code isDisposed()} is genuinely {@code false} while cached, and only then
     * evicts and watches both handles flip to terminally released.
     */
    @Test
    void anEvictedChatModelsHttpClientAndConnectionPoolAreActuallyClosed() throws Exception {
        com.sun.net.httpserver.HttpServer loopback = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        loopback.createContext("/ping", exchange -> {
            byte[] body = "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        loopback.start();
        try {
            String baseUrl = "http://127.0.0.1:" + loopback.getAddress().getPort();
            cache.chatModelFor(entry("vendor-c", baseUrl, 30_000));
            DynamicChatModelCache.Entry evictee = cache.entryFor("vendor-c");
            assertThat(evictee.jdkClient().isTerminated()).isFalse();      // alive while cached

            // One real connection through the ENTRY'S OWN pool — makes isDisposed() falsifiable.
            reactor.netty.http.client.HttpClient.create(evictee.connectionProvider())
                    .get().uri(baseUrl + "/ping")
                    .responseContent().aggregate().asString()
                    .block(java.time.Duration.ofSeconds(5));
            assertThat(evictee.connectionProvider().isDisposed()).isFalse();   // pool live, in use

            cache.chatModelFor(entry("vendor-c", baseUrl + "/v2", 30_000));    // row change → evict
            cache.awaitCloses();

            // The handles the cache owned on the ChatModel's behalf are terminally released — the
            // JDK client's threads/connections are gone and the netty pool (which held a REAL
            // connection moments ago) is disposed. This is the assertion GC-dereferencing can
            // never satisfy.
            await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(evictee.jdkClient().isTerminated()).isTrue();
                assertThat(evictee.connectionProvider().isDisposed()).isTrue();
            });
        } finally {
            loopback.stop(0);
        }
    }

    // ── Sweep: a snapshot swap closes removed/disabled/changed providers promptly ──

    @Test
    void theSnapshotSweepClosesProvidersThatVanishedOrWereDisabled() {
        cache.chatModelFor(entry("vendor-d", "http://localhost:9/v1", 30_000));
        cache.chatModelFor(entry("vendor-e", "http://localhost:9/v1", 30_000));
        DynamicChatModelCache.Entry removed = cache.entryFor("vendor-d");
        DynamicChatModelCache.Entry disabled = cache.entryFor("vendor-e");

        // The new snapshot: vendor-d is GONE, vendor-e is disabled.
        RegistrySnapshot.ProviderEntry vendorEDisabled = new RegistrySnapshot.ProviderEntry(
                "vendor-e", "openai_compatible", "http://localhost:9/v1",
                Map.of(), Map.of(), 30_000, false, "env:HOME", true);
        cache.sweep(snapshotWith(Map.of("vendor-e", vendorEDisabled)));
        cache.awaitCloses();

        assertThat(cache.size()).isZero();
        // isTerminated() is a REAL signal even for a never-used JDK client (its selector thread
        // shuts down on close) — the netty-side release mechanics are proven non-vacuously in
        // proof (c) above; this test proves the sweep TRIGGERS the same close path.
        await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(removed.jdkClient().isTerminated()).isTrue();
            assertThat(disabled.jdkClient().isTerminated()).isTrue();
        });
    }

    // ── Credentials: an unresolvable ref never builds a client ──

    @Test
    void anUnresolvableCredentialRefRefusesToBuildInsteadOfCallingWithNoKey() {
        RegistrySnapshot.ProviderEntry noSuchEnv = new RegistrySnapshot.ProviderEntry(
                "vendor-f", "openai_compatible", "http://localhost:9/v1",
                Map.of(), Map.of(), 30_000, true, "env:POINTSMAN_DEFINITELY_NOT_SET_ANYWHERE", false);

        assertThatThrownBy(() -> cache.chatModelFor(noSuchEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("POINTSMAN_DEFINITELY_NOT_SET_ANYWHERE")
                .hasMessageContaining("Refusing to build");
        assertThat(cache.size()).isZero();               // nothing half-built was cached

        RegistrySnapshot.ProviderEntry badScheme = new RegistrySnapshot.ProviderEntry(
                "vendor-g", "openai_compatible", "http://localhost:9/v1",
                Map.of(), Map.of(), 30_000, true, "vault:some/path", false);
        assertThatThrownBy(() -> cache.chatModelFor(badScheme))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unsupported scheme");
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /** env:HOME — always present — so builds succeed; the base_url is never contacted. */
    private static RegistrySnapshot.ProviderEntry entry(String name, String baseUrl, int timeoutMs) {
        return new RegistrySnapshot.ProviderEntry(name, "openai_compatible", baseUrl,
                Map.of(), Map.of(), timeoutMs, true, "env:HOME", true);
    }

    private static RegistrySnapshot snapshotWith(Map<String, RegistrySnapshot.ProviderEntry> providers) {
        return new RegistrySnapshot(1L, Map.of(), Map.of(), java.util.List.of(), Map.of(), providers);
    }
}
