package io.illg.gateway.routing;

import io.illg.gateway.registry.ModelRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Resolves model aliases defined in {@code illg.models.aliases} before the
 * model name reaches the router or any provider.
 *
 * <h2>Use cases</h2>
 * <ul>
 *   <li><b>Deprecated IDs</b>: {@code claude-3-haiku-20240307} → {@code claude-haiku-4-5}</li>
 *   <li><b>Short aliases</b>: {@code claude-haiku} → {@code claude-haiku-4-5}</li>
 *   <li><b>Provider renames</b>: {@code gpt-4} → {@code gpt-4o}</li>
 * </ul>
 *
 * <h2>Design</h2>
 * <p>Resolution is exact, case-sensitive string lookup — no fuzzy matching.
 * Typos that don't appear in the alias map (e.g. {@code claude-haiku-4-5-6})
 * are passed through unchanged.  The intra-provider fallback logic in
 * {@link ModelRouter} handles those cases separately: when the intended provider
 * returns a {@link io.illg.gateway.exception.ModelNotFoundException}, the router
 * retries with the provider's configured default model before cascading to
 * other providers.
 *
 * <h2>Thread safety</h2>
 * <p>The underlying alias map is immutable after construction — safe for
 * concurrent use under virtual threads.
 */
@Component
public class ModelAliasResolver {

    private static final Logger log = LoggerFactory.getLogger(ModelAliasResolver.class);

    private final ModelRegistry registry;

    public ModelAliasResolver(ModelRegistry registry) {
        this.registry = registry;
        log.info("ModelAliasResolver reads the registry snapshot ({} alias(es) at construction)",
                registry.snapshot() == null ? 0 : registry.snapshot().aliases().size());
    }

    /**
     * Returns the canonical model name for {@code requestedModel}.
     *
     * <p>If no alias is configured, returns {@code requestedModel} unchanged.
     * {@code null} and blank inputs are returned as-is without modification.
     *
     * @param requestedModel the model name supplied by the caller (may be null)
     * @return the canonical model name, or {@code requestedModel} if no alias exists
     */
    public String resolve(String requestedModel) {
        if (requestedModel == null || requestedModel.isBlank()) {
            return requestedModel;
        }
        String canonical = registry.snapshot().aliases().get(requestedModel);
        if (canonical != null) {
            log.debug("Resolved model alias: '{}' → '{}'", requestedModel, canonical);
            return canonical;
        }
        return requestedModel;
    }
}
