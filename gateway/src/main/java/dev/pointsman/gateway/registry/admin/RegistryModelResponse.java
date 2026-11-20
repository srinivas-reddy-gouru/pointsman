package dev.pointsman.gateway.registry.admin;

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
        boolean enabled,
        Instant deprecatedAt,
        List<String> tags,
        dev.pointsman.gateway.registry.Lifecycle lifecycle,
        Instant retirementDate,
        String successorModel,
        String family,
        Instant createdAt,
        Instant updatedAt,
        /** Declared prompt-cache rates (null = undeclared: the overstating input-rate fallback
         *  applies and CachePricingObserver announces it). Wire: cache_read_per1k - the digit
         *  trap, same as input_per1k. */
        BigDecimal cacheReadPer1k,
        BigDecimal cacheWritePer1k,
        /** N-2a (Ruling S): the DERIVED successor-narrowing warnings — what this RETIRED model
         *  claimed that its successor lacks. Never stored; recomputed per read from the one
         *  {@link dev.pointsman.gateway.registry.SuccessorNarrowing} derivation, so it is identical
         *  regardless of which door created the edge. Omitted from the wire when empty
         *  (silence-on-superset is a hard requirement — no cry-wolf). Mirrors the D-S2-4
         *  key-write warnings shape. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<String> warnings,
        /** A separate input ceiling below the shared window, where the row declares one (V49). */
        Integer maxInput,
        /** REFUSE or TRUNCATE: what the provider does with an over-ask (V49). Null reads REFUSE. */
        String contextOverflow, String revision,
        /** PF-AO-1 (V68): extra exact native response ids accepted as this row's serving identity. */
        List<String> acceptedResponseModels) {

    static RegistryModelResponse of(RegistryModel m, String providerName, List<String> warnings) {
        return new RegistryModelResponse(m.getId(), providerName, m.getModelId(), m.getAliases(),
                m.getInputPer1k(), m.getOutputPer1k(), m.getContextWindow(), m.getMaxOutput(),
                m.getCapabilities(), m.getFallbackModel(), m.isEnabled(),
                m.getDeprecatedAt(), m.getTags(), m.getLifecycle(), m.getRetirementDate(),
                m.getSuccessorModel(), m.getFamily(), m.getCreatedAt(), m.getUpdatedAt(),
                m.getCacheReadPer1k(), m.getCacheWritePer1k(), warnings,
                m.getMaxInput(), m.getContextOverflow(), m.getRevision(), m.getAcceptedResponseModels());
    }
}
