package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.UUID;

/**
 * One sibling OUTBOUND key as the admin API returns it.
 *
 * <p><b>The ref, never a resolved value.</b> {@code credential_ref} is the {@code env:NAME}
 * pointer that is already stored; {@code credential_resolves} says whether that variable is set on
 * THIS instance. Between them an operator can diagnose a dead key without the read surface ever
 * holding a secret - the same contract {@link RegistryProviderResponse} keeps for the primary, and
 * the reason the credential grammar is an env pointer in the first place.
 */
public record RegistryProviderCredentialResponse(
        UUID id,
        @JsonProperty("provider_id") UUID providerId,
        String label,
        @JsonProperty("credential_ref") String credentialRef,
        @JsonProperty("credential_resolves") boolean credentialResolves,
        boolean enabled,
        @JsonProperty("tpm_limit") Long tpmLimit,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt) {

    static RegistryProviderCredentialResponse of(RegistryProviderCredential row) {
        return new RegistryProviderCredentialResponse(row.getId(), row.getProviderId(),
                row.getLabel(), row.getCredentialRef(),
                RegistryProviderResponse.credentialResolves(row.getCredentialRef()),
                row.isEnabled(), row.getTpmLimit(), row.getCreatedAt(), row.getUpdatedAt());
    }
}
