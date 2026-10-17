package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

/**
 * {@code GET /admin/organizations/{orgId}/default-model} (16 Oct 2026): the tenant's default model and who it reaches.
 *
 * <p>The counts are over the organisation's ACTIVE keys, from one indexed aggregate ({@code api_keys.org_id}), never a
 * scan per key. {@code keysRefusing} counts keys whose own override refuses a request with no model; when the gateway
 * setting itself is refuse, every key without an override refuses too, which is why the gateway setting is reported
 * beside it. {@code known} says whether the default names a registered model, an alias or a routing group; an unknown
 * name is not an error (the write stays free text, and resolution happens per request inside each key's allowed set),
 * but a key with no default of its own then continues down the blank-model path.
 */
public record OrgDefaultModelResponse(
        @JsonProperty("org_id") UUID orgId,
        @JsonProperty("default_model") String defaultModel,
        @JsonProperty("known") Boolean known,
        @JsonProperty("gateway_omitted_model") String gatewayOmittedModel,
        @JsonProperty("keys_active") long keysActive,
        @JsonProperty("keys_inheriting") long keysInheriting,
        @JsonProperty("keys_own_default") long keysOwnDefault,
        @JsonProperty("keys_refusing") long keysRefusing) { }
