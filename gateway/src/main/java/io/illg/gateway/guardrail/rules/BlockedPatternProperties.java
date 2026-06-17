package io.illg.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Config for {@link BlockedPatternRule}: {@code illg.guardrails.rules.blocked-pattern}. */
@ConfigurationProperties("illg.guardrails.rules.blocked-pattern")
public record BlockedPatternProperties(Boolean enabled, String mode, List<String> patterns) {
    public BlockedPatternProperties {
        if (enabled == null) enabled = true;
        if (mode == null || mode.isBlank()) mode = "enforce";
        if (patterns == null) patterns = List.of();
    }
}
