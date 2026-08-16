package dev.pointsman.gateway.proxy;

import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The generic adapter, proven end-to-end against an in-JVM loopback stub — <b>no real provider, no
 * real network</b>, but a REAL HTTP hop: a provider ROW goes in (base_url + env-ref credential +
 * extra_headers), and the wire truth comes out (Authorization header carries the resolved env value,
 * extra headers arrive, the OpenAI-shape response maps back through {@link OpenAiDtoMapper}).
 *
 * <p>Plus the failure contract: a missing/disabled row or an unresolvable credential surfaces as a
 * typed {@link ProviderUnavailableException} — chain-advancing, never a silent null-key call.
 */
class OpenAiCompatibleProviderTest {

    private static HttpServer stub;
    private static String baseUrl;
    private static final AtomicReference<Map<String, List<String>>> seenHeaders = new AtomicReference<>();

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);
    private final OpenAiCompatibleProvider provider =
            new OpenAiCompatibleProvider("stub-vendor", registry, cache,
                    new ProviderExceptionMapper(List.of()));

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            seenHeaders.set(Map.copyOf(exchange.getRequestHeaders()));
            byte[] body = """
                    {"id":"chatcmpl-stub","object":"chat.completion","created":1720000000,
                     "model":"stub-model","choices":[{"index":0,
                       "message":{"role":"assistant","content":"hello from the row-built client"},
                       "finish_reason":"stop"}],
                     "usage":{"prompt_tokens":7,"completion_tokens":5,"total_tokens":12}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @AfterEach
    void shutdownCache() {
        cache.shutdown();
    }

    // ── The call-through: row in, wire truth out ─────────────────────────────

    @Test
    void aProviderRowServesACompletionWithTheResolvedCredentialAndExtraHeadersOnTheWire() {
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                "stub-vendor", "openai_compatible", baseUrl,
                Map.of(), Map.of("X-Vendor-Tenant", "acme"), 10_000, true, "env:HOME", true);
        when(registry.snapshot()).thenReturn(snapshotWith(row, modelBoundTo("stub-model", "stub-vendor")));

        ChatCompletionResponse response = provider.complete(request("stub-model"));

        assertThat(response.choices().get(0).message().content())
                .isEqualTo("hello from the row-built client");
        assertThat(response.usage().totalTokens()).isEqualTo(12);

        // The wire truth: the env ref resolved to the ACTUAL value and left as a Bearer token,
        // and the row's extra_headers arrived. Rows in, headers out — no code written.
        Map<String, List<String>> wire = seenHeaders.get();
        assertThat(wire.get("Authorization"))
                .containsExactly("Bearer " + System.getenv("HOME"));
        assertThat(wire.get("X-vendor-tenant")).containsExactly("acme");
    }

    @Test
    void supportsExactlyTheModelsTheSnapshotBindsToThisProvider() {
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                "stub-vendor", "openai_compatible", baseUrl,
                Map.of(), Map.of(), 10_000, true, "env:HOME", true);
        when(registry.snapshot()).thenReturn(snapshotWith(row, modelBoundTo("stub-model", "stub-vendor")));

        assertThat(provider.supports("stub-model")).isTrue();
        assertThat(provider.supports("gpt-4o")).isFalse();      // bound elsewhere / unknown
        assertThat(provider.supports(null)).isFalse();
    }

    // ── Observation parity (the audit after the retry find) ──────────────────

    /**
     * Dynamic ChatModels must observe through the SAME ObservationRegistry the autoconfigured code
     * beans use — the builder default is NOOP, which would silently blind every gen_ai dashboard to
     * row-backed provider traffic. Proven end to end: a capturing handler on a real registry sees
     * the chat observation for a call served by a row-built client.
     */
    @Test
    void dynamicChatModelsObserveThroughTheSharedObservationRegistry() {
        List<String> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.micrometer.observation.ObservationRegistry obs =
                io.micrometer.observation.ObservationRegistry.create();
        obs.observationConfig().observationHandler(
                new io.micrometer.observation.ObservationHandler<io.micrometer.observation.Observation.Context>() {
                    @Override
                    public boolean supportsContext(io.micrometer.observation.Observation.Context context) {
                        return true;
                    }

                    @Override
                    public void onStart(io.micrometer.observation.Observation.Context context) {
                        observed.add(context.getName());
                    }
                });
        DynamicChatModelCache observingCache = new DynamicChatModelCache(
                new SimpleMeterRegistry(), obs, java.util.Optional.empty());
        try {
            RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                    "obs-vendor", "openai_compatible", baseUrl,
                    Map.of(), Map.of(), 10_000, true, "env:HOME", true);
            when(registry.snapshot()).thenReturn(
                    snapshotWith(row, modelBoundTo("stub-model", "obs-vendor")));
            OpenAiCompatibleProvider observingProvider = new OpenAiCompatibleProvider(
                    "obs-vendor", registry, observingCache, new ProviderExceptionMapper(List.of()));

            observingProvider.complete(request("stub-model"));

            assertThat(observed)
                    .as("the row-built ChatModel must emit Spring AI's chat observation")
                    .anyMatch(name -> name.startsWith("gen_ai"));
        } finally {
            observingCache.shutdown();
        }
    }

    // ── The failure contract: typed, loud, chain-advancing ───────────────────

    @Test
    void aMissingOrDisabledRowSurfacesAsProviderUnavailableNotANullCall() {
        when(registry.snapshot()).thenReturn(snapshotWith(null, Map.of()));   // row gone
        assertThatThrownBy(() -> provider.complete(request("stub-model")))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasStackTraceContaining("missing");

        RegistrySnapshot.ProviderEntry disabled = new RegistrySnapshot.ProviderEntry(
                "stub-vendor", "openai_compatible", baseUrl,
                Map.of(), Map.of(), 10_000, false, "env:HOME", true);
        when(registry.snapshot()).thenReturn(snapshotWith(disabled, Map.of()));
        assertThatThrownBy(() -> provider.complete(request("stub-model")))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasStackTraceContaining("disabled");
    }

    @Test
    void anUnresolvableCredentialSurfacesAsProviderUnavailableWithTheActionableCause() {
        RegistrySnapshot.ProviderEntry badRef = new RegistrySnapshot.ProviderEntry(
                "stub-vendor", "openai_compatible", baseUrl,
                Map.of(), Map.of(), 10_000, true, "env:POINTSMAN_NOT_SET_ANYWHERE", false);
        when(registry.snapshot()).thenReturn(snapshotWith(badRef, Map.of()));

        assertThatThrownBy(() -> provider.complete(request("stub-model")))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasStackTraceContaining("POINTSMAN_NOT_SET_ANYWHERE");
        assertThat(cache.size()).isZero();                       // no half-built client cached
    }

    @Test
    void streamingSurfacesTheSameTypedFailureInBand() {
        when(registry.snapshot()).thenReturn(snapshotWith(null, Map.of()));
        reactor.test.StepVerifier.create(provider.stream(request("stub-model")))
                .expectError(ProviderUnavailableException.class)
                .verify(java.time.Duration.ofSeconds(5));
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private static ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(model,
                List.of(new ChatMessage("user", "ping", null)), 64, 0.0, false);
    }

    private static Map<String, RegistrySnapshot.ModelEntry> modelBoundTo(String modelId, String providerName) {
        return Map.of(modelId, new RegistrySnapshot.ModelEntry(providerName, modelId,
                null, null, null, null, Map.of(), null, null, List.of()));
    }

    private static RegistrySnapshot snapshotWith(RegistrySnapshot.ProviderEntry row,
                                                 Map<String, RegistrySnapshot.ModelEntry> models) {
        Map<String, RegistrySnapshot.ProviderEntry> providers =
                row == null ? Map.of() : Map.of(row.name(), row);
        return new RegistrySnapshot(1L, models, Map.of(), List.of(), Map.of(), providers);
    }
}
