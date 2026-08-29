package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The write shape for one sibling OUTBOUND key (Arc G phase 4).
 *
 * <p><b>{@code credential_ref} is accepted on CREATE and refused on UPDATE.</b> Replacing the
 * secret behind a live key is a rotation, and a rotation has its own endpoint because it has its
 * own lifecycle question (what happens to the client already built from the old ref) and deserves
 * its own audit verb. Folding it into a general update would put "renamed the key" and "swapped
 * the account's secret" in one indistinguishable entry.
 *
 * @param label    operator-facing, unique within the provider. Renameable, which is exactly why
 *                 the ledger and the metrics correlate on the row's id instead.
 * @param credentialRef {@code env:NAME} - a reference, never a secret. Create only.
 * @param enabled  null on create means enabled
 * @param tpmLimit this key's own tokens-per-minute ceiling, or null for none declared (which is
 *                 infinite headroom). A number and not a vocabulary: the moment a limit wants a
 *                 window or a condition it is a rule, and rules belong to the rules engine.
 */
public record RegistryProviderCredentialRequest(
        String label,
        @JsonProperty("credential_ref") String credentialRef,
        Boolean enabled,
        @JsonProperty("tpm_limit") Long tpmLimit) {
}
