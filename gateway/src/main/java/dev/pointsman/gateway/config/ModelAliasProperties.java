package dev.pointsman.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Collections;
import java.util.Map;

/**
 * YAML-bound model alias map.
 *
 * <pre>
 * pointsman:
 *   models:
 *     aliases:
 *       "claude-3-haiku-20240307": "claude-haiku-4-5"
 *       "gpt-4":                   "gpt-4o"
 * </pre>
 *
 * <p>The gateway resolves aliases <em>before</em> routing, so callers can use
 * deprecated or slightly mis-typed model names and still reach the correct
 * provider and model.
 *
 * <p>Aliases are matched by exact, case-sensitive string equality.
 * Arbitrary typos that do not appear in this map are handled separately by
 * the intra-provider fallback logic in
 * {@link dev.pointsman.gateway.routing.ModelRouter}.
 */
@ConfigurationProperties(prefix = "pointsman.models")
public record ModelAliasProperties(Map<String, String> aliases) {

    /** Defensive copy — ensures the map is immutable and never null. */
    public ModelAliasProperties {
        aliases = aliases != null ? Map.copyOf(aliases) : Collections.emptyMap();
    }
}
