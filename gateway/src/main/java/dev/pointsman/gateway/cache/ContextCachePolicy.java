package dev.pointsman.gateway.cache;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Resolves the effective {@link ContextMode} (and its tunables) for a request. Like
 * {@link CacheThresholds} / {@link TemperatureCachePolicy}, the global default is read from the
 * {@link Environment} on every call so it can be retuned <strong>at runtime without a restart</strong>
 * (a dashboard can {@code POST /actuator/env} {@code pointsman.cache.context-mode}). A per-request override
 * (the {@code X-Cache-Context-Mode} header) always wins.
 *
 * <pre>
 * # switch a running instance to GPTCache-style summarization, no restart:
 * curl -X POST localhost:8080/actuator/env \
 *   -H 'Content-Type: application/json' \
 *   -d '{"name":"pointsman.cache.context-mode","value":"summarize"}'
 * </pre>
 */
@Component
public class ContextCachePolicy {

    private final Environment env;

    public ContextCachePolicy(Environment env) {
        this.env = env;
    }

    /** The mode for this request: the per-request override if present, else the live global default. */
    public ContextMode effectiveMode(ContextMode requestOverride) {
        if (requestOverride != null) {
            return requestOverride;
        }
        ContextMode configured = ContextMode.parse(env.getProperty("pointsman.cache.context-mode"));
        return configured != null ? configured : ContextMode.EXACT_PREFIX;
    }

    /** Window size for {@link ContextMode#RECENT_WINDOW}; live from the Environment, default 4 turns. */
    public int recentWindowTurns() {
        Integer n = env.getProperty("pointsman.cache.context.recent-window-turns", Integer.class);
        return (n != null && n > 0) ? n : 4;
    }
}
