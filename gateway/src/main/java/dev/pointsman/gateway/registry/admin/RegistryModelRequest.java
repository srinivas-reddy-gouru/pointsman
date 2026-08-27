package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import dev.pointsman.gateway.registry.Lifecycle;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Control-plane write shape for one model row ({@code POST}/{@code PUT /admin/registry/models}).
 *
 * <p>Wire format is snake_case ({@code provider_name}, {@code model_id}, {@code input_per1k}, …)
 * via the record-wide {@link JsonNaming} — the same convention as every other {@code /admin/**}
 * DTO (the provider DTOs' per-field {@code @JsonProperty}, the identity DTOs). Pinned by
 * {@code RegistryModelWireFormatTest}; note Jackson's SNAKE_CASE does not split before digits,
 * so {@code inputPer1k → input_per1k} (not {@code input_per_1k}).
 *
 * <p>V11 additions: {@code lifecycle} (null reads as ACTIVE — an update to a non-ACTIVE row must
 * therefore SEND its lifecycle or the monotonicity check refuses the accidental regression,
 * REQ-REG-03), {@code retirementDate} (required when DEPRECATED, REQ-REG-04),
 * {@code successorModel} (the lifecycle edge — validated to an existing non-RETIRED model),
 * {@code family}, and {@code noSuccessorAck} (the explicit acknowledgment that a RETIRED model
 * deliberately has no successor).
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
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
        /** RETIRED - kept on the request shape so the door SEES the field and refuses a write
         *  that sets it with the reason (validate()), instead of Jackson's lenient parse
         *  silently dropping it - the silent-ignore would be the lying-controls shape again. */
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
