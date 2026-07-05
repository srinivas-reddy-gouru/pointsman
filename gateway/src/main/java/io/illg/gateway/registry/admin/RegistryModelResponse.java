package io.illg.gateway.registry.admin;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Control-plane read shape for one model row. */
public record RegistryModelResponse(
        UUID id,
        String providerName,
        String modelId,
        List<String> aliases,
        BigDecimal inputPer1k,
        BigDecimal outputPer1k,
        Integer contextWindow,
        Integer maxOutput,
        Map<String, Object> capabilities,
        String fallbackModel,
        List<String> routingPatterns,
        boolean enabled,
        Instant deprecatedAt,
        List<String> tags,
        io.illg.gateway.registry.Lifecycle lifecycle,
        Instant retirementDate,
        String successorModel,
        String family,
        Instant createdAt,
        Instant updatedAt) {

    static RegistryModelResponse of(RegistryModel m, String providerName) {
        return new RegistryModelResponse(m.getId(), providerName, m.getModelId(), m.getAliases(),
                m.getInputPer1k(), m.getOutputPer1k(), m.getContextWindow(), m.getMaxOutput(),
                m.getCapabilities(), m.getFallbackModel(), m.getRoutingPatterns(), m.isEnabled(),
                m.getDeprecatedAt(), m.getTags(), m.getLifecycle(), m.getRetirementDate(),
                m.getSuccessorModel(), m.getFamily(), m.getCreatedAt(), m.getUpdatedAt());
    }

    static RegistryModelResponse of(RegistryModel m, java.util.Map<java.util.UUID, String> providerNames) {
        return of(m, providerNames.get(m.getProviderId()));
    }
}
