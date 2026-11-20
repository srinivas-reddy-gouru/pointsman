package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.ProviderReadTimeoutConfig;
import dev.pointsman.gateway.config.ProviderTemperatureDefaultsConfig;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.LlmProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatAutoConfiguration;
import org.springframework.ai.model.ollama.autoconfigure.OllamaApiAutoConfiguration;
import org.springframework.ai.model.ollama.autoconfigure.OllamaChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real SDK and Boot client, loopback provider accepts the connection but never responds. */
class NativeProviderReadTimeoutTest {
    private ServerSocket silent;
    private ExecutorService pool;
    private final List<Socket> held = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws Exception {
        silent = new ServerSocket(0, 20, InetAddress.getLoopbackAddress());
        pool = Executors.newCachedThreadPool();
        pool.submit(() -> {
            while (!silent.isClosed()) {
                try { held.add(silent.accept()); } catch (Exception e) { return; }
            }
        });
    }

    @AfterEach void stop() throws Exception {
        silent.close();
        for (Socket socket : held) socket.close();
        pool.shutdownNow();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"anthropic,false", "anthropic,true", "ollama,false", "ollama,true"})
    void silentProviderEndsAtDefaultOrExplicitRowTimeout(String provider, boolean rowOverride) {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, HttpClientAutoConfiguration.class,
                        RestClientAutoConfiguration.class, WebClientAutoConfiguration.class,
                        SpringAiRetryAutoConfiguration.class, ToolCallingAutoConfiguration.class))
                .withUserConfiguration(ProviderReadTimeoutConfig.class, ProviderTemperatureDefaultsConfig.class)
                .withBean(ProviderExceptionMapper.class, () -> new ProviderExceptionMapper(List.of()))
                .withBean(TokenEstimator.class, () -> new TokenEstimator(64))
                .withBean(io.micrometer.core.instrument.MeterRegistry.class,
                        io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
                .withPropertyValues("spring.ai.retry.max-attempts=1",
                        "pointsman.providers.default-timeout-ms=" + (rowOverride ? 60000 : 1200),
                        "spring.ai.anthropic.api-key=placeholder-test-only",
                        "spring.ai.anthropic.base-url=http://127.0.0.1:" + silent.getLocalPort(),
                        "spring.ai.ollama.base-url=http://127.0.0.1:" + silent.getLocalPort(),
                        "spring.ai.ollama.init.pull-model-strategy=never");
        if (rowOverride) {
            var registry = mock(ModelRegistry.class);
            var snapshot = mock(RegistrySnapshot.class);
            when(registry.snapshot()).thenReturn(snapshot);
            when(snapshot.providers()).thenReturn(Map.of(provider, new RegistrySnapshot.ProviderEntry(
                    provider, provider, null, Map.of(), Map.of(), 1200, true, "env:SHELL", true)));
            runner = runner.withBean(ModelRegistry.class, () -> registry);
        }
        runner = provider.equals("anthropic")
                ? runner.withConfiguration(AutoConfigurations.of(AnthropicChatAutoConfiguration.class))
                        .withUserConfiguration(AnthropicProvider.class)
                : runner.withConfiguration(AutoConfigurations.of(OllamaApiAutoConfiguration.class,
                        OllamaChatAutoConfiguration.class)).withUserConfiguration(OllamaProvider.class);
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            LlmProvider adapter = ctx.getBean(LlmProvider.class);
            var request = new ChatCompletionRequest(provider.equals("anthropic") ? "claude-test" : "llama-test",
                    List.of(new ChatMessage("user", "ping")), 16, null, false);
            long started = System.nanoTime();
            var call = pool.submit(() -> {
                try { return adapter.complete(request); }
                finally { assertThat(ProviderReadTimeout.current()).as("thread binding cleared").isNull(); }
            });
            assertThatThrownBy(() -> call.get(8, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class)
                    .hasCauseInstanceOf(GatewayException.class);
            assertThat((System.nanoTime() - started) / 1_000_000)
                    .as("1,200 ms read bound, not test watchdog or provider shutdown").isBetween(1000L, 6000L);
            assertThat(held).as("provider accepted a connection").hasSize(1);
            assertThat(silent.isClosed()).isFalse();
        });
    }
}
