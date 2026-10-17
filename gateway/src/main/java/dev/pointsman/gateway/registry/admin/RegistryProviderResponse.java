package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A providers row as the admin API returns it. {@code credential_resolves} tells the operator
 * whether the referenced env var is set on THIS instance — the value itself never appears.
 * {@code extra_headers} is returned as stored: operator-supplied, credential-shaped names refused
 * at write, but not otherwise a secret boundary — the redacted surfaces are the import plan's
 * diff and the export ({@code HeaderRedaction}), not this per-row admin read.
 */
public record RegistryProviderResponse(
        UUID id,
        String name,
        @JsonProperty("adapter_type") String adapterType,
        @JsonProperty("base_url") String baseUrl,
        @JsonProperty("credential_ref") String credentialRef,
        @JsonProperty("credential_resolves") boolean credentialResolves,
        Map<String, Object> quirks,
        @JsonProperty("extra_headers") Map<String, Object> extraHeaders,
        @JsonProperty("timeout_ms") Integer timeoutMs,
        boolean enabled,
        @JsonProperty("probe_status") String probeStatus,
        @JsonProperty("probe_at") Instant probeAt, String revision) {

    static RegistryProviderResponse of(RegistryProvider row) {
        return new RegistryProviderResponse(row.getId(), row.getName(), row.getAdapterType(),
                row.getBaseUrl(), row.getCredentialRef(), credentialResolves(row.getCredentialRef()),
                row.getQuirks(), row.getExtraHeaders(), row.getTimeoutMs(), row.isEnabled(),
                row.getProbeStatus(), row.getProbeAt(), row.getRevision());
    }

    /** Same rule the data plane applies: null/blank is fine (code adapters), env: must resolve. */
    static boolean credentialResolves(String ref) {
        if (ref == null || ref.isBlank()) {
            return true;
        }
        if (!ref.startsWith("env:")) {
            return false;
        }
        String value = System.getenv(ref.substring(4));
        return value != null && !value.isBlank();
    }
}
