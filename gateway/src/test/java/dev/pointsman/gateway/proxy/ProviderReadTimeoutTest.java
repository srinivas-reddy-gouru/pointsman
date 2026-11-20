package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.ProviderReadTimeoutConfig;
import dev.pointsman.gateway.config.ProviderTemperatureDefaultsConfig;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Successor of gb3: the built-in OpenAI synchronous client honours the configured provider read timeout. Found live: a
 * provider that accepted a synchronous request and never answered held it until the fixture was stopped (about 321 s, six
 * runs), because Spring Boot's shared client builder, from which Spring AI builds that client, has no read timeout.
 *
 * <p>Built from Spring AI's real auto-configuration (as TemperatureOmissionWireTest does) against a local socket that
 * accepts, reads and never answers. The bound send ends at the bound while the socket is still silent and open; the
 * control, an unbound send through the same client, is still waiting after three seconds.
 */
class ProviderReadTimeoutTest {

    private ServerSocket silent;
    private final List<Socket> held = new CopyOnWriteArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @BeforeEach
    void start() throws Exception {
        silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        pool.submit(() -> {
            while (!silent.isClosed()) {
                try {
                    Socket s = silent.accept();
                    held.add(s);   // accepted, read by the kernel, never answered
                } catch (Exception e) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void stop() throws Exception {
        silent.close();
        for (Socket s : held) {
            s.close();
        }
        pool.shutdownNow();
    }

    private ApplicationContextRunner codeBacked() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, HttpClientAutoConfiguration.class,
                        RestClientAutoConfiguration.class, WebClientAutoConfiguration.class,
                        SpringAiRetryAutoConfiguration.class, ToolCallingAutoConfiguration.class,
                        OpenAiChatAutoConfiguration.class))
                .withUserConfiguration(ProviderTemperatureDefaultsConfig.class, ProviderReadTimeoutConfig.class)
                .withPropertyValues("spring.ai.retry.max-attempts=1", "spring.ai.openai.api-key=sk-test-not-a-key",
                        "spring.ai.openai.base-url=http://127.0.0.1:" + silent.getLocalPort());
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest("gpt-test", List.of(new ChatMessage("user", "ping")), 16, null, false);
    }

    @Test
    @DisplayName("a silent provider: the bound synchronous send ends at the configured read timeout, the socket still open")
    void theBoundSendEndsAtTheReadTimeout() {
        codeBacked().run(ctx -> {
            OpenAiProvider bounded = new OpenAiProvider(ctx.getBean(OpenAiChatModel.class),
                    new ProviderExceptionMapper(List.of()), () -> Duration.ofMillis(1200));
            long t0 = System.nanoTime();
            // Guarded: without the bound this send never ends (the control below), so the test bounds itself and fails at
            // 15 s instead of hanging the run (the red-first tree of 13 Nov hung here before this guard).
            Future<?> call = pool.submit(() -> bounded.complete(request()));
            assertThatThrownBy(() -> call.get(15, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(GatewayException.class);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(ms).as("ended by the 1,200 ms bound, not by the provider").isBetween(1100L, 6000L);
            assertThat(silent.isClosed()).as("the provider never answered and is still listening").isFalse();
            assertThat(held).as("the request reached the provider").isNotEmpty();
        });
    }

    @Test
    @DisplayName("control: the same client with no bound is still waiting after three seconds")
    void anUnboundSendIsNotEnded() {
        codeBacked().run(ctx -> {
            OpenAiProvider unbound = new OpenAiProvider(ctx.getBean(OpenAiChatModel.class),
                    new ProviderExceptionMapper(List.of()), () -> null);
            Future<?> call = pool.submit(() -> unbound.complete(request()));
            assertThatThrownBy(() -> call.get(3, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            call.cancel(true);   // the socket is closed in @AfterEach, which ends the read
        });
    }

    @Test
    @DisplayName("the factory Boot would have used still serves every send no adapter bound a timeout to")
    void unboundSendsKeepBootsFactory() {
        codeBacked().run(ctx -> {
            ProviderReadTimeoutRequestFactory f = ctx.getBean(ProviderReadTimeoutRequestFactory.class);
            assertThat(f.delegate()).isNotInstanceOf(ProviderReadTimeoutRequestFactory.class).isNotNull();
            assertThat(ProviderReadTimeout.current()).isNull();
            assertThat(ProviderReadTimeout.withSync(Duration.ofSeconds(7), ProviderReadTimeout::current)).isEqualTo(Duration.ofSeconds(7));
            assertThat(ProviderReadTimeout.current()).as("unbound again after the send").isNull();
        });
    }

    @Test
    @DisplayName("the timeout is the openai row's timeout_ms when set (explicit override), else the configured default")
    void theRowOverridesTheDefault() {
        assertThat(OpenAiProvider.readTimeoutFor(null, 60_000)).isEqualTo(Duration.ofSeconds(60));
        var registry = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.ModelRegistry.class);
        var snapshot = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.RegistrySnapshot.class);
        var row = new dev.pointsman.gateway.registry.RegistrySnapshot.ProviderEntry("openai", "openai", null,
                java.util.Map.of(), java.util.Map.of(), 4_500, true, "env:OPENAI_API_KEY", true);
        org.mockito.Mockito.when(registry.snapshot()).thenReturn(snapshot);
        org.mockito.Mockito.when(snapshot.providers()).thenReturn(java.util.Map.of("openai", row));
        assertThat(OpenAiProvider.readTimeoutFor(registry, 60_000)).isEqualTo(Duration.ofMillis(4_500));
        var noRow = new dev.pointsman.gateway.registry.RegistrySnapshot.ProviderEntry("openai", "openai", null,
                java.util.Map.of(), java.util.Map.of(), null, true, "env:OPENAI_API_KEY", true);
        org.mockito.Mockito.when(snapshot.providers()).thenReturn(java.util.Map.of("openai", noRow));
        assertThat(OpenAiProvider.readTimeoutFor(registry, 60_000)).isEqualTo(Duration.ofSeconds(60));
    }
}
