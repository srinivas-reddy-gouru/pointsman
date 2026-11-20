package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

/**
 * What a quality-guarded response vouches for, sealed by {@link QualityReceiptSeal} and returned as
 * {@code X-Quality-Receipt}. A validator submits it back with its assessment; everything about WHICH model served,
 * for WHICH organization, under WHICH profile and policy is read from here, never from the submitter. That is what
 * makes wrong-model and wrong-tenant attribution impossible rather than merely checked.
 *
 * @param decisionId    the gateway-minted decision id
 * @param orgId         the organization the request was served for (the receipt's binding)
 * @param servedModel   the model of the attempt that actually served (after any fallback)
 * @param profileId     the quality profile in force, or null when none applied
 * @param policyVersion the policy version in force, or null when none was loaded
 * @param servingKey    digest of the serving conditions (profile, model, registry row, pipeline)
 * @param routeState    {@code qualified} or {@code baseline}
 * @param issuedAtMs    issue time, for the late-label window
 */
public record QualityReceipt(
        @JsonProperty("d") String decisionId,
        @JsonProperty("o") UUID orgId,
        @JsonProperty("m") String servedModel,
        @JsonProperty("p") String profileId,
        @JsonProperty("pv") Long policyVersion,
        @JsonProperty("sk") String servingKey,
        @JsonProperty("st") String routeState,
        @JsonProperty("iat") long issuedAtMs) {

    public static final String WIRE_PREFIX = "q1.";

    public boolean sealable() {
        return decisionId != null && !decisionId.isBlank() && orgId != null && servedModel != null
                && servingKey != null && routeState != null;
    }
}
