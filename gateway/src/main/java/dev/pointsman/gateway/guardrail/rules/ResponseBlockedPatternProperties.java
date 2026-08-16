package dev.pointsman.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Config for {@link ResponseBlockedPatternRule}: {@code pointsman.guardrails.rules.response-blocked-pattern}. */
@ConfigurationProperties("pointsman.guardrails.rules.response-blocked-pattern")
public record ResponseBlockedPatternProperties(Boolean enabled, String mode, List<String> patterns) {
    public ResponseBlockedPatternProperties {
        if (enabled == null) enabled = true;
        if (mode == null || mode.isBlank()) mode = "enforce";
        if (patterns == null) patterns = List.of();
    }
}
