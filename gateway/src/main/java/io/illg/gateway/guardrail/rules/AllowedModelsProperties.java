package io.illg.gateway.guardrail.rules;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Config for {@link AllowedModelsRule}: {@code illg.guardrails.rules.allowed-models}. Empty = allow all. */
@ConfigurationProperties("illg.guardrails.rules.allowed-models")
public record AllowedModelsProperties(Boolean enabled, String mode, List<String> models) {
    public AllowedModelsProperties {
        if (enabled == null) enabled = true;
        if (mode == null || mode.isBlank()) mode = "enforce";
        if (models == null) models = List.of();
    }
}
