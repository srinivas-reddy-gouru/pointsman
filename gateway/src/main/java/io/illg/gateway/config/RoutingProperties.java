package io.illg.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * YAML-driven routing rules that map model-name patterns to provider names.
 *
 * <pre>
 * illg:
 *   routing:
 *     default-provider: openai
 *     rules:
 *       - provider: openai
 *         patterns: ["^gpt-.*", "^o[13]-.*", "^chatgpt-.*"]
 *       - provider: anthropic
 *         patterns: ["^claude-.*"]
 *       - provider: ollama
 *         patterns: ["^llama.*", "^mistral.*", "^phi.*"]
 * </pre>
 *
 * <h2>Why external config instead of hardcoded {@code supports()} checks?</h2>
 * <p>Routing is a <em>policy decision</em>; provider capability is a
 * <em>technical declaration</em>. Keeping them separate means:
 * <ul>
 *   <li>A new model prefix (e.g. {@code deepseek-r2}) needs one YAML line, no Java edit.</li>
 *   <li>The Week 8 bandit router replaces only the
 *       {@link io.illg.gateway.routing.RouterStrategy} implementation — provider
 *       capability declarations ({@code supports()}) are unaffected.</li>
 *   <li>Different deployments (staging vs. prod) can use different routing rules
 *       without recompiling.</li>
 * </ul>
 *
 * <p>{@link io.illg.gateway.routing.LlmProvider#supports} still exists as a
 * <em>capability</em> declaration — it is used only for model substitution during
 * fallback, not for primary routing decisions.
 */
@ConfigurationProperties(prefix = "illg.routing")
public record RoutingProperties(
        List<RoutingRule> rules,
        String defaultProvider
) {

    /**
     * A single routing rule: a provider name plus one or more regex patterns.
     * The first rule whose pattern matches the requested model name wins.
     */
    public record RoutingRule(
            String provider,
            List<String> patterns
    ) {}

    /** Apply defaults when values are absent from YAML. */
    public RoutingProperties {
        if (defaultProvider == null || defaultProvider.isBlank()) defaultProvider = "openai";
        if (rules == null) rules = List.of();
    }
}
