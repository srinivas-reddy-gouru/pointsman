package dev.pointsman.gateway.registry.admin;

import java.util.*;
import java.math.BigDecimal;
import java.time.Instant;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.tenancy.AdminException;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

/** Conditional dashboard edit. Absent preserves; explicit null clears nullable fields. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record RegistryModelEdit(String expectedRevision,
        PatchField<String> providerName,
        PatchField<String> modelId,
        PatchField<List<String>> aliases,
        PatchField<BigDecimal> inputPer1k,
        PatchField<BigDecimal> outputPer1k,
        PatchField<Integer> contextWindow,
        PatchField<Integer> maxOutput,
        PatchField<Map<String, Object>> capabilities,
        PatchField<String> fallbackModel,
        PatchField<List<String>> routingPatterns,
        PatchField<Boolean> enabled,
        PatchField<Instant> deprecatedAt,
        PatchField<List<String>> tags,
        PatchField<Lifecycle> lifecycle,
        PatchField<Instant> retirementDate,
        PatchField<String> successorModel,
        PatchField<String> family,
        PatchField<Boolean> noSuccessorAck,
        PatchField<BigDecimal> cacheReadPer1k,
        PatchField<BigDecimal> cacheWritePer1k,
        PatchField<Integer> maxInput,
        PatchField<String> contextOverflow,
        PatchField<List<String>> acceptedResponseModels) {
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknown(String key, Object value) { throw AdminException.badRequest("Unknown edit field: " + key); }

    public void check(String actual) {
        if (expectedRevision == null || expectedRevision.isBlank()) throw AdminException.badRequest("expected_revision is required");
        if (!expectedRevision.equals(actual)) throw AdminException.conflict("This row changed. Your draft is retained; reload the row and review before submitting again.");
    }
    private static <T> T pick(PatchField<T> field, T current) { return field == null ? current : field.value(); }
    private static <T> T required(PatchField<T> field, T current) {
        if (field != null && field.clears()) throw AdminException.badRequest("Required fields cannot be cleared");
        return pick(field, current);
    }
    RegistryModelRequest merge(RegistryModel row, RegistryProvider provider) {
        return new RegistryModelRequest(
                required(providerName, provider.getName()),
                required(modelId, row.getModelId()),
                pick(aliases, row.getAliases()),
                pick(inputPer1k, row.getInputPer1k()),
                pick(outputPer1k, row.getOutputPer1k()),
                pick(contextWindow, row.getContextWindow()),
                pick(maxOutput, row.getMaxOutput()),
                pick(capabilities, row.getCapabilities()),
                pick(fallbackModel, row.getFallbackModel()),
                pick(routingPatterns, null),
                required(enabled, row.isEnabled()),
                pick(deprecatedAt, row.getDeprecatedAt()),
                pick(tags, row.getTags()),
                required(lifecycle, row.getLifecycle()),
                pick(retirementDate, row.getRetirementDate()),
                pick(successorModel, row.getSuccessorModel()),
                pick(family, row.getFamily()),
                required(noSuccessorAck, row.getLifecycle() == Lifecycle.RETIRED && row.getSuccessorModel() == null),
                pick(cacheReadPer1k, row.getCacheReadPer1k()),
                pick(cacheWritePer1k, row.getCacheWritePer1k()),
                pick(maxInput, row.getMaxInput()),
                pick(contextOverflow, row.getContextOverflow()),
                pick(acceptedResponseModels, row.getAcceptedResponseModels()));
    }
}
