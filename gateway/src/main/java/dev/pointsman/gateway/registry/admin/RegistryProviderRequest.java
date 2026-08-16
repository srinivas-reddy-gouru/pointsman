package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Create/update payload for a providers row. {@code credential_ref} is a REFERENCE
 * ({@code env:NAME}) — the secret itself never crosses this API.
 */
public record RegistryProviderRequest(
        String name,
        @JsonProperty("adapter_type") String adapterType,
        @JsonProperty("base_url") String baseUrl,
        @JsonProperty("credential_ref") String credentialRef,
        Map<String, Object> quirks,
        @JsonProperty("extra_headers") Map<String, Object> extraHeaders,
        @JsonProperty("timeout_ms") Integer timeoutMs,
        boolean enabled) {
}
