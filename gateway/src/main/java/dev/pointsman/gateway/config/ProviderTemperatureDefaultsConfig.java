package dev.pointsman.gateway.config;

import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * KI-12: a request WITHOUT a temperature reaches the code-backed OpenAI and Anthropic adapters' providers without one.
 *
 * <p>Spring AI's chat properties start from a built-in default temperature - 0.7 for OpenAI
 * ({@code OpenAiChatProperties.DEFAULT_TEMPERATURE}), 0.8 for Anthropic ({@code AnthropicChatModel.DEFAULT_TEMPERATURE})
 * - and the chat models merge those defaults into every request that does not set its own. So a caller who sent no
 * temperature was served at a value nobody chose, and a model that accepts only its default (gpt-5-nano, 400) refused
 * the request. The registry-row path had the same inheritance through {@code OpenAiChatModel.builder()} and is fixed
 * where those models are built ({@code DynamicChatModelCache}).
 *
 * <p>Precedence, for every adapter:
 * <ol>
 *   <li>the caller's {@code temperature}, including an explicit 0, as sent (a row's {@code temperatureClamp} quirk may
 *       clamp it into the row's declared range);</li>
 *   <li>a deliberate operator default: a row's single-valued {@code temperatureClamp} (rows), or an explicitly
 *       configured {@code spring.ai.openai.chat.options.temperature} / {@code spring.ai.anthropic.chat.options.temperature}
 *       (code-backed adapters; property or environment variable), which this class leaves untouched;</li>
 *   <li>otherwise nothing is sent and the provider's own default applies - the value the semantic cache already
 *       assumes for an absent temperature (TemperatureCachePolicy, ruling R4).</li>
 * </ol>
 * Runs after property binding, before the chat models are built from {@code getOptions()}.
 */
@Configuration(proxyBeanMethods = false)
public class ProviderTemperatureDefaultsConfig {

    static final String OPENAI_TEMPERATURE = "spring.ai.openai.chat.options.temperature";
    static final String ANTHROPIC_TEMPERATURE = "spring.ai.anthropic.chat.options.temperature";

    @Bean
    static BeanPostProcessor providerTemperatureDefaults(Environment environment) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof OpenAiChatProperties openAi && !environment.containsProperty(OPENAI_TEMPERATURE)) {
                    openAi.getOptions().setTemperature(null);
                } else if (bean instanceof AnthropicChatProperties anthropic
                        && !environment.containsProperty(ANTHROPIC_TEMPERATURE)) {
                    anthropic.getOptions().setTemperature(null);
                }
                return bean;
            }
        };
    }
}
