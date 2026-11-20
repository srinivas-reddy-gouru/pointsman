package dev.pointsman.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configures the <em>default models</em> used when a provider is invoked as a
 * fallback (i.e., the original request targeted a different provider).
 *
 * <pre>
 * pointsman:
 *   providers:
 *     openai-fallback-model: gpt-4o-mini
 *     anthropic-fallback-model: claude-haiku-4-5
 *     ollama-fallback-model: llama3.2
 * </pre>
 */
@ConfigurationProperties(prefix = "pointsman.providers")
public record ProviderProperties(
    String openaiFallbackModel,
    String anthropicFallbackModel,
    String ollamaFallbackModel
) {
    public ProviderProperties {
        if (openaiFallbackModel   == null) openaiFallbackModel   = "gpt-4o-mini";
        if (anthropicFallbackModel == null) anthropicFallbackModel = "claude-haiku-4-5";
        if (ollamaFallbackModel   == null) ollamaFallbackModel   = "llama3.2";
    }
}
