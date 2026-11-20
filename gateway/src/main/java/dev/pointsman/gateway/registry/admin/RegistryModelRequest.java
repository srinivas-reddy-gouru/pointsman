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
        boolean noSuccessorAck,
        /** Declared prompt-cache READ rate per 1k tokens (V37 columns; the admin door was the
         *  missing writer - direct SQL was the only way in while a 200k-token request ledgered
         *  every cached token at the full input rate). Wire spelling per the documented digit
         *  trap: {@code cache_read_per1k} (SNAKE_CASE does not split before digits) while the
         *  DB column is {@code cache_read_per_1k}. Null = undeclared (the overstating fallback
         *  prices cached tokens at the input rate and CachePricingObserver announces it). */
        BigDecimal cacheReadPer1k,
        /** Declared prompt-cache WRITE rate per 1k tokens - the read rate's twin. */
        BigDecimal cacheWritePer1k,
        /** A separate input ceiling BELOW the shared {@code context_window}, where the provider
         *  publishes one (V49). Null means none is known, and the window is the ceiling. It is
         *  never derived from {@code context_window - max_output}: most models publish no such
         *  limit, and deriving one would invent a ceiling for every one of them. */
        Integer maxInput,
        /** What the PROVIDER does when input plus requested output exceeds the shared window
         *  (V49): {@code REFUSE} or {@code TRUNCATE}. Null reads as REFUSE, the assumption that
         *  cannot admit something the provider will reject. Declared per row because the same
         *  adapter serves models of both kinds. */
        String contextOverflow,
        /** PF-AO-1 (V68): EXTRA exact native response ids this deployment accepts as its serving identity (a documented
         *  alias or dated snapshot), besides {@code model_id}, which is always accepted. Null or empty = only
         *  {@code model_id}. At most 16, each 1..96 characters of {@code [A-Za-z0-9._:/@+-]}, no duplicates, never
         *  {@code model_id} itself and never another row's model id or alias. */
        List<String> acceptedResponseModels) {

    /** Pre-V68 shape: no extra accepted response ids. */
    public RegistryModelRequest(String providerName, String modelId, List<String> aliases,
                                BigDecimal inputPer1k, BigDecimal outputPer1k, Integer contextWindow,
                                Integer maxOutput, Map<String, Object> capabilities, String fallbackModel,
                                List<String> routingPatterns, boolean enabled, Instant deprecatedAt,
                                List<String> tags, Lifecycle lifecycle, Instant retirementDate,
                                String successorModel, String family, boolean noSuccessorAck,
                                BigDecimal cacheReadPer1k, BigDecimal cacheWritePer1k,
                                Integer maxInput, String contextOverflow) {
        this(providerName, modelId, aliases, inputPer1k, outputPer1k, contextWindow, maxOutput,
                capabilities, fallbackModel, routingPatterns, enabled, deprecatedAt, tags,
                lifecycle, retirementDate, successorModel, family, noSuccessorAck,
                cacheReadPer1k, cacheWritePer1k, maxInput, contextOverflow, null);
    }

    /** Pre-V49 shape: no separate input ceiling, and the provider is assumed to REFUSE an
     *  over-ask rather than truncate. Every caller that predates the context-semantics change. */
    public RegistryModelRequest(String providerName, String modelId, List<String> aliases,
                                BigDecimal inputPer1k, BigDecimal outputPer1k, Integer contextWindow,
                                Integer maxOutput, Map<String, Object> capabilities, String fallbackModel,
                                List<String> routingPatterns, boolean enabled, Instant deprecatedAt,
                                List<String> tags, Lifecycle lifecycle, Instant retirementDate,
                                String successorModel, String family, boolean noSuccessorAck,
                                BigDecimal cacheReadPer1k, BigDecimal cacheWritePer1k) {
        this(providerName, modelId, aliases, inputPer1k, outputPer1k, contextWindow, maxOutput,
                capabilities, fallbackModel, routingPatterns, enabled, deprecatedAt, tags,
                lifecycle, retirementDate, successorModel, family, noSuccessorAck,
                cacheReadPer1k, cacheWritePer1k, null, null);
    }

    /** Pre-V11 shape (existing callers/tests): ACTIVE lifecycle, no successor/family/ack. */
    public RegistryModelRequest(String providerName, String modelId, List<String> aliases,
                                BigDecimal inputPer1k, BigDecimal outputPer1k, Integer contextWindow,
                                Integer maxOutput, Map<String, Object> capabilities, String fallbackModel,
                                List<String> routingPatterns, boolean enabled, Instant deprecatedAt,
                                List<String> tags) {
        this(providerName, modelId, aliases, inputPer1k, outputPer1k, contextWindow, maxOutput,
                capabilities, fallbackModel, routingPatterns, enabled, deprecatedAt, tags,
                null, null, null, null, false, null, null, null, null);
    }

    /** The effective lifecycle: absent reads as ACTIVE (the column default). */
    public Lifecycle effectiveLifecycle() {
        return lifecycle == null ? Lifecycle.ACTIVE : lifecycle;
    }
}
