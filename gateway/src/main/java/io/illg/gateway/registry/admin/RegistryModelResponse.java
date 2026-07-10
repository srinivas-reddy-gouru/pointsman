package io.illg.gateway.registry.admin;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Control-plane read shape for one model row. Wire format is snake_case via {@link JsonNaming} —
 * uniform with the rest of {@code /admin/**} (see {@link RegistryModelRequest} for the digit
 * caveat: {@code input_per1k}). Pinned by {@code RegistryModelWireFormatTest}.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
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
