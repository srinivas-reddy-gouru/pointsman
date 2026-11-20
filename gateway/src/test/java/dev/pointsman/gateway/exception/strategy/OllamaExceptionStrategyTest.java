package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests {@link OllamaExceptionStrategy}.
 *
 * <p>Ollama has no provider-specific overrides — all error handling falls through
 * to the generic pipeline in {@link AbstractProviderExceptionStrategy}.
 * The most common Ollama failure (server not running) produces a {@link ConnectException}.
 */
class OllamaExceptionStrategyTest {

    private final OllamaExceptionStrategy strategy = new OllamaExceptionStrategy();

    private static final String PROVIDER = "ollama";
    private static final String MODEL    = "llama3.2";

    // ── supports() ────────────────────────────────────────────────────────────

    @Test
    void supportsOllama() {
        assertThat(strategy.supports("ollama")).isTrue();
    }

    @Test
    void doesNotSupportOtherProviders() {
        assertThat(strategy.supports("openai")).isFalse();
        assertThat(strategy.supports("anthropic")).isFalse();
        assertThat(strategy.supports("OLLAMA")).isFalse();
        assertThat(strategy.supports(null)).isFalse();
    }

    // ── Connection refused — most common Ollama failure ───────────────────────

    @Test
    void connectExceptionMapsToProviderUnavailable() {
        var ex = new ConnectException("Connection refused: localhost/127.0.0.1:11434");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void unknownHostMapsToProviderUnavailable() {
        var ex = new UnknownHostException("ollama-host");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    // ── Timeout ───────────────────────────────────────────────────────────────

    @Test
    void socketTimeoutMapsToProviderTimeout() {
        var ex = new SocketTimeoutException("Read timed out");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderTimeoutException.class);
    }

    // ── HTTP errors ───────────────────────────────────────────────────────────

    @Test
    void http500MapsTooBadGatewayException() {
        var ex = HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
                HttpHeaders.EMPTY, "ollama error".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    @Test
    void http503MapsToProviderUnavailable() {
        var ex = HttpServerErrorException.create(
                HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    // ── Generic catch-all ─────────────────────────────────────────────────────

    @Test
    void unknownExceptionMappsToBadGatewayException() {
        var ex = new RuntimeException("something went wrong in Ollama");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    // ── Pass-through ──────────────────────────────────────────────────────────

    @Test
    void alreadyTypedGatewayExceptionPassesThroughUnchanged() {
        var original = new ProviderUnavailableException(PROVIDER, MODEL, null);

        assertThat(strategy.map(PROVIDER, MODEL, original)).isSameAs(original);
    }
}
