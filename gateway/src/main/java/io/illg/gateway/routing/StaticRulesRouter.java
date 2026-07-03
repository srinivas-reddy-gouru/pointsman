package io.illg.gateway.routing;

import io.illg.gateway.config.RoutingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * YAML-driven {@link RouterStrategy} that matches model names against
 * pre-compiled regular expressions to select a provider.
 *
 * <h2>Matching rules</h2>
 * <ol>
 *   <li>Rules are evaluated in the order they appear in YAML.</li>
 *   <li>The first rule whose pattern matches (case-insensitive, anywhere in the string
 *       unless the pattern anchors with {@code ^}) wins.</li>
 *   <li>If no rule matches, {@code defaultProvider} from YAML is returned.</li>
 * </ol>
 *
 * <h2>YAML example</h2>
 * <pre>
 * illg:
 *   routing:
 *     default-provider: openai
 *     rules:
 *       - provider: openai
 *         patterns: ["^gpt-", "^o[13]-", "^chatgpt-"]
 *       - provider: anthropic
 *         patterns: ["^claude-"]
 *       - provider: ollama
 *         patterns: ["^llama", "^mistral", "^phi", "^gemma",
 *                    "^qwen", "^deepseek", "^codellama"]
 * </pre>
 *
 * <h2>Adding a new model at runtime</h2>
 * <p>Add a pattern to the matching provider's {@code patterns} list in YAML
 * and restart the gateway — no Java change required.
 *
 * <h2>Adding a new provider</h2>
 * <p>Add a new {@code - provider: gemini} block to YAML <em>and</em> create a
 * {@code @Service} that implements {@link LlmProvider} — that is the only Java
 * change required. This class and {@link ModelRouter} need no modification.
 *
 * <h2>Week 8 seam</h2>
 * <p>The bandit-based {@code AdaptiveRouter} will implement {@link RouterStrategy}
 * and be injected into {@link ModelRouter} in place of this class. This class
 * will then serve as the static fallback when the policy service is unavailable.
 */
@Component
public class StaticRulesRouter implements RouterStrategy {

    private static final Logger log = LoggerFactory.getLogger(StaticRulesRouter.class);

    /** Patterns come pre-compiled off the registry snapshot; the default provider stays yaml config. */
    private final io.illg.gateway.registry.ModelRegistry registry;
    private final String defaultProvider;

    public StaticRulesRouter(io.illg.gateway.registry.ModelRegistry registry, RoutingProperties props) {
        this.registry = registry;
        this.defaultProvider = props.defaultProvider();
        log.info("StaticRulesRouter reads the registry snapshot ({} pattern(s) at construction); "
                + "default-provider={}",
                registry.snapshot() == null ? 0 : registry.snapshot().routingPatterns().size(),
                defaultProvider);
    }

    // ── RouterStrategy ─────────────────────────────────────────────────────────

    /**
     * Returns the provider name for the first YAML rule whose pattern matches
     * {@code model} (case-insensitive). Falls back to {@code default-provider}
     * if no rule matches.
     */
    @Override
    public String selectProvider(String model) {
        if (model == null || model.isBlank()) {
            log.warn("selectProvider called with blank model; returning default '{}'", defaultProvider);
            return defaultProvider;
        }

        return registry.snapshot().routingPatterns().stream()
                .filter(r -> r.pattern().matcher(model).find())
                .map(io.illg.gateway.registry.RegistrySnapshot.RoutingPattern::provider)
                .findFirst()
                .orElseGet(() -> {
                    log.debug("No routing rule matched model='{}'; using default '{}'",
                            model, defaultProvider);
                    return defaultProvider;
                });
    }

    // ── Internal ───────────────────────────────────────────────────────────────

}
