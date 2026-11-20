package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A rotation: one new {@code env:NAME} behind an EXISTING member, and nothing else.
 *
 * <p>The shape carries a single field on purpose. A rotation that could also rename or re-limit
 * the member would be two decisions in one audit entry, and the whole reason rotation is not a
 * create plus a delete is that the member's IDENTITY has to survive it - the ledger's
 * {@code provider_credential_id}, the cooldown key and the ChatModel cache key all correlate on
 * that id, and re-creating the row would orphan every historical usage row from the key that wrote
 * it while a 429 landing between the two writes would cool a member that no longer exists.
 */
public record RotateProviderCredentialRequest(
        @JsonProperty("credential_ref") String credentialRef) {
}
