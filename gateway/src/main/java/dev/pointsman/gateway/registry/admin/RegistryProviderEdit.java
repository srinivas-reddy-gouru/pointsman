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
public record RegistryProviderEdit(String expectedRevision,
        PatchField<String> name,
        PatchField<String> adapterType,
        PatchField<String> baseUrl,
        PatchField<String> credentialRef,
        PatchField<Map<String, Object>> quirks,
        PatchField<Map<String, Object>> extraHeaders,
        PatchField<Integer> timeoutMs,
        PatchField<Boolean> enabled) {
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
    RegistryProviderRequest merge(RegistryProvider row) {
        return new RegistryProviderRequest(
                required(name, row.getName()),
                required(adapterType, row.getAdapterType()),
                pick(baseUrl, row.getBaseUrl()),
                pick(credentialRef, row.getCredentialRef()),
                pick(quirks, row.getQuirks()),
                pick(extraHeaders, row.getExtraHeaders()),
                pick(timeoutMs, row.getTimeoutMs()),
                required(enabled, row.isEnabled()));
    }
}
