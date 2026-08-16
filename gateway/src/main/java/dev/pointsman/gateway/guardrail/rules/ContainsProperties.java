package dev.pointsman.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Config for {@link ContainsRule}: {@code pointsman.guardrails.rules.contains}. GR-3 ships
 *  {@code enabled:false} (Ruling G-C — every new check is opt-in). */
@ConfigurationProperties("pointsman.guardrails.rules.contains")
public record ContainsProperties(Boolean enabled, String mode, List<String> words,
                                 String operator, Boolean not) {
    public ContainsProperties {
        if (enabled == null) enabled = false;
        if (mode == null || mode.isBlank()) mode = "enforce";
        if (words == null) words = List.of();
        if (operator == null || operator.isBlank()) operator = "any";
        if (not == null) not = false;
    }
}
