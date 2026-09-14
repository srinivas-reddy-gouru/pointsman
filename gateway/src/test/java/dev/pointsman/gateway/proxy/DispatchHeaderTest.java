package dev.pointsman.gateway.proxy;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B1: what the carrier puts on the wire, against an in-JVM loopback stub (no provider, no Spring context). */
class DispatchHeaderTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> seen = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String value = exchange.getRequestHeaders().getFirst(DispatchHeader.NAME);
            seen.put(exchange.getRequestURI().getPath(), value == null ? "<absent>" : value);
            byte[] body = "{}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        host = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        stub.stop(0);
    }

    @BeforeEach
    void clear() {
        seen.clear();
    }

    private static RestClient rest(String presetHeader) {
        RestClient.Builder builder = RestClient.builder().requestInterceptor(DispatchHeader.restInterceptor());
        if (presetHeader != null) builder.defaultHeader(DispatchHeader.NAME, presetHeader);
        return builder.build();
    }

    private static WebClient web(String presetHeader) {
        WebClient.Builder builder = WebClient.builder().filter(DispatchHeader.webFilter());
        if (presetHeader != null) builder.defaultHeader(DispatchHeader.NAME, presetHeader);
        return builder.build();
    }

    @Test
    void aSyncSendCarriesItsIdAndASendWithoutOneCarriesNothing() {
        UUID id = UUID.randomUUID();
        DispatchHeader.withSync(id, () -> rest(null).get().uri(host + "/sync-with").retrieve().toBodilessEntity());
        rest(null).get().uri(host + "/sync-without").retrieve().toBodilessEntity();
        assertThat(seen).containsEntry("/sync-with", id.toString()).containsEntry("/sync-without", "<absent>");
    }

    @Test
    void theCarriedIdReplacesAPresetValueSoARowCannotSpoofIt() {
        UUID id = UUID.randomUUID();
        DispatchHeader.withSync(id, () -> rest("spoofed").get().uri(host + "/sync-spoof").retrieve().toBodilessEntity());
        Flux<String> stream = web("spoofed").get().uri(host + "/stream-spoof").retrieve().bodyToFlux(String.class);
        DispatchHeader.withStream(id, stream).blockLast(Duration.ofSeconds(5));
        assertThat(seen).containsEntry("/sync-spoof", id.toString()).containsEntry("/stream-spoof", id.toString());
    }

    @Test
    void theSyncIdIsClearedEvenWhenTheSendThrows() {
        assertThatThrownBy(() -> DispatchHeader.withSync(UUID.randomUUID(), () -> {
            throw new IllegalStateException("the send failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(DispatchHeader.currentSyncId()).as("a later unrelated call on this thread must not inherit it").isNull();
        rest(null).get().uri(host + "/after-failure").retrieve().toBodilessEntity();
        assertThat(seen).containsEntry("/after-failure", "<absent>");
    }

    @Test
    void aStreamCarriesItsIdOnlyWhereItWasWritten() {
        UUID id = UUID.randomUUID();
        Flux<String> carried = web(null).get().uri(host + "/stream-with").retrieve().bodyToFlux(String.class);
        DispatchHeader.withStream(id, carried).blockLast(Duration.ofSeconds(5));
        web(null).get().uri(host + "/stream-without").retrieve().bodyToFlux(String.class).blockLast(Duration.ofSeconds(5));
        DispatchHeader.withStream(null, web(null).get().uri(host + "/stream-null").retrieve().bodyToFlux(String.class))
                .blockLast(Duration.ofSeconds(5));
        assertThat(seen).containsEntry("/stream-with", id.toString())
                .containsEntry("/stream-without", "<absent>")
                .containsEntry("/stream-null", "<absent>");
    }
}
