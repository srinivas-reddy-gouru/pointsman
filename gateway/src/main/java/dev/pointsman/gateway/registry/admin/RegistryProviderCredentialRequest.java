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
 * <p><b>PUT is a patch</b> (review finding 8.12): a field the body does not carry keeps the row's
 * value. Before, the label was patched, {@code enabled} defaulted to true (an update that never
 * mentioned it re-enabled a disabled key) and the ceiling was REPLACED (an update that never
 * mentioned it erased a declared ceiling, silently - the lying-control class). The ceiling is a
 * {@link PatchField} so that the wire's two silences stay distinct: an absent {@code tpm_limit}
 * deserializes to {@code null} (keep), an explicit {@code "tpm_limit": null} to a clear marker,
 * a number to a value (set). {@link #tpmLimitValue()} is the create-side read that collapses the
 * three. (An {@code Optional} cannot do this: Jackson's jdk8 module reads an absent creator
 * property as an empty Optional too - the first version of this fix, caught by its own wire test.)
 *
 * @param enabled  null on create means enabled; null on update means unchanged
 * @param tpmLimit this key's own tokens-per-minute ceiling: null when the body did not mention it,
 *                 a clear to remove it, a positive number to declare it (no declared ceiling is
 *                 infinite headroom). A number and not a vocabulary: the moment a limit wants a
 *                 window or a condition it is a rule, and rules belong to the rules engine.
 */
public record RegistryProviderCredentialRequest(
        String label,
        @JsonProperty("credential_ref") String credentialRef,
        Boolean enabled,
        @JsonProperty("tpm_limit") PatchField<Long> tpmLimit) {

    /** True when the body carried {@code tpm_limit} at all (a value or an explicit null). */
    public boolean mentionsTpmLimit() {
        return tpmLimit != null;
    }

    /** The declared ceiling as a plain value: null for both "not mentioned" and "explicitly none". */
    public Long tpmLimitValue() {
        return tpmLimit == null || tpmLimit.clears() ? null : tpmLimit.value();
    }
}
