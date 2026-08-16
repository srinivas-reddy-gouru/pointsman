package dev.pointsman.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Config for {@link PiiRule}: {@code pointsman.guardrails.rules.pii}. Default <em>off</em> + {@code monitor}
 * — regex PII has false positives, so it's opt-in and shadow-first.
 */
@ConfigurationProperties("pointsman.guardrails.rules.pii")
public record PiiProperties(Boolean enabled, String mode, String action, List<String> types) {
    public PiiProperties {
        if (enabled == null) enabled = false;
        if (mode == null || mode.isBlank()) mode = "monitor";
        if (action == null || action.isBlank()) action = "redact";   // redact | block
        if (types == null || types.isEmpty()) types = List.of("EMAIL", "SSN", "CREDIT_CARD");
    }
}
