package dev.pointsman.gateway.guardrail.detect;

import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The same shape as the hosted embedder's window, found by looking for it: a setting that is
 * required only once a feature is selected, caught at boot by an empty-string sentinel, where the
 * generated reference used to read "defaults to empty" and nothing pinned the Spring binding that
 * turns an absent {@code pointsman.guardrails.pii.presidio.url} into the refusal.
 *
 * <p>The refusal exists so that selecting Presidio and forgetting its URL cannot quietly become
 * the regex engine while the operator believes Presidio is classifying. Lightweight runner, no
 * boot, no transport call: the transport is a lambda and settings are a mock because neither is
 * reached before the refusal.
 */
class PresidioBindingTest {

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
                .withUserConfiguration(PiiEngineConfig.class)
                .withBean(SimpleMeterRegistry.class)
                .withBean(ExternalCallTransport.class,
                        () -> (url, headerName, headerValue, body, timeoutMs) -> "{}")
                .withBean(GuardrailSettings.class, () -> Mockito.mock(GuardrailSettings.class))
                .withPropertyValues(properties);
    }

    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }

    @Test
    @DisplayName("engine=presidio with no analyzer url: the context refuses, naming the property")
    void presidioWithoutAUrlRefusesTheBoot() {
        runner("pointsman.guardrails.pii.engine=presidio").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(causes(ctx.getStartupFailure()))
                    .contains("pointsman.guardrails.pii.presidio.url")
                    .contains("presidio");
        });
    }

    @Test
    @DisplayName("engine=presidio with a url: the Presidio engine is what binds")
    void presidioWithAUrlBinds() {
        runner("pointsman.guardrails.pii.engine=presidio",
               "pointsman.guardrails.pii.presidio.url=http://127.0.0.1:9/analyze")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(PiiEngine.class).getClass().getSimpleName())
                            .isEqualTo("PresidioEngine");
                });
    }

    @Test
    @DisplayName("engine unset: regex, and the presidio url is not required")
    void theDefaultEngineNeedsNoUrl() {
        runner().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(PiiEngine.class).getClass().getSimpleName())
                    .isEqualTo("RegexEngine");
        });
    }
}
