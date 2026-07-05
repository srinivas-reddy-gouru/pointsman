package io.illg.gateway.registry.admin;

import io.illg.gateway.registry.Lifecycle;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Control-plane write shape for one model row ({@code POST}/{@code PUT /admin/registry/models}).
 *
 * <p>V11 additions: {@code lifecycle} (null reads as ACTIVE — an update to a non-ACTIVE row must
 * therefore SEND its lifecycle or the monotonicity check refuses the accidental regression,
 * REQ-REG-03), {@code retirementDate} (required when DEPRECATED, REQ-REG-04),
 * {@code successorModel} (the lifecycle edge — validated to an existing non-RETIRED model),
 * {@code family}, and {@code noSuccessorAck} (the explicit acknowledgment that a RETIRED model
 * deliberately has no successor).
 */
public record RegistryModelRequest(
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
        Lifecycle lifecycle,
        Instant retirementDate,
        String successorModel,
        String family,
        boolean noSuccessorAck) {

    /** Pre-V11 shape (existing callers/tests): ACTIVE lifecycle, no successor/family/ack. */
    public RegistryModelRequest(String providerName, String modelId, List<String> aliases,
                                BigDecimal inputPer1k, BigDecimal outputPer1k, Integer contextWindow,
                                Integer maxOutput, Map<String, Object> capabilities, String fallbackModel,
                                List<String> routingPatterns, boolean enabled, Instant deprecatedAt,
                                List<String> tags) {
        this(providerName, modelId, aliases, inputPer1k, outputPer1k, contextWindow, maxOutput,
                capabilities, fallbackModel, routingPatterns, enabled, deprecatedAt, tags,
                null, null, null, null, false);
    }

    /** The effective lifecycle: absent reads as ACTIVE (the column default). */
    public Lifecycle effectiveLifecycle() {
        return lifecycle == null ? Lifecycle.ACTIVE : lifecycle;
    }
}
