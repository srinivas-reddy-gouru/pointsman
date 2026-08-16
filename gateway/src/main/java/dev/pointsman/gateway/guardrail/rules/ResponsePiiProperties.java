package dev.pointsman.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Config for {@link ResponsePiiRule}: {@code pointsman.guardrails.rules.response-pii}. Default off + monitor. */
@ConfigurationProperties("pointsman.guardrails.rules.response-pii")
public record ResponsePiiProperties(Boolean enabled, String mode, List<String> types) {
    public ResponsePiiProperties {
        if (enabled == null) enabled = false;
        if (mode == null || mode.isBlank()) mode = "monitor";
        if (types == null || types.isEmpty()) types = List.of("EMAIL", "SSN", "CREDIT_CARD");
    }
}
