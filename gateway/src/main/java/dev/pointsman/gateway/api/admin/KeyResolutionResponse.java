package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.routing.ResolutionPolicy;

import java.util.UUID;

/**
 * {@code GET /admin/keys/{keyId}/resolution} (16 Oct 2026): what a request on this key gets when it names no model, an
 * unknown model or a model outside its allowed set - per field, the value stored on the key, the value requests actually
 * get, and where that value comes from.
 *
 * <p>Two reasons it exists. The policy write ({@code PUT /admin/keys/{id}/policy}) replaces every field and null clears,
 * so an editor must read every field before it writes any. And a setting shown without its source invites a wrong
 * belief: a key with no stored value looks "unset" while its requests follow the tenant's default or the gateway's
 * setting. The effective values come from the same functions the request path uses
 * ({@link ResolutionPolicy#forKey}, {@link IdentityResolver#effectiveDefaultModel}), never a second copy of the rules.
 *
 * @param tenantDefaultModel the organisation's default, shown so the editor can name what "use the tenant default" means
 */
public record KeyResolutionResponse(
        @JsonProperty("key_id") UUID keyId,
        @JsonProperty("default_model") Field defaultModel,
        @JsonProperty("omitted_model") Field omittedModel,
        @JsonProperty("unknown_model") Field unknownModel,
        @JsonProperty("on_denied") Field onDenied,
        @JsonProperty("fallback_mode") String fallbackMode,
        @JsonProperty("route_preference") String routePreference,
        @JsonProperty("successor_inherits_allowlist") Boolean successorInheritsAllowlist,
        @JsonProperty("tenant_default_model") String tenantDefaultModel) {

    /** The value set on this key. */
    public static final String SOURCE_KEY = "key";
    /** The organisation's default model (default_model only). */
    public static final String SOURCE_TENANT = "tenant";
    /** The gateway-wide pointsman.resolution.* setting. */
    public static final String SOURCE_GATEWAY = "gateway";
    /** Nothing sets it (default_model only): a request with no model continues down the blank-model path. */
    public static final String SOURCE_NONE = "none";

    /**
     * @param stored    what the key row holds (null = nothing stored)
     * @param effective what requests on this key get
     * @param source    one of {@link #SOURCE_KEY}, {@link #SOURCE_TENANT}, {@link #SOURCE_GATEWAY}, {@link #SOURCE_NONE}
     * @param inherited what requests would get with nothing stored on the key (the tenant default, or the gateway
     *                  setting), so an editor can name what "use the inherited value" means even while the key overrides it
     */
    public record Field(String stored, String effective, String source, String inherited) { }

    public static KeyResolutionResponse of(ApiKey key, Organization org, ResolutionPolicy gateway) {
        ResolutionPolicy effective = ResolutionPolicy.forKey(gateway.unknownModel(), gateway.onDenied(),
                gateway.omittedModel(), key.getResolutionUnknownModel(), key.getResolutionOnDenied(),
                key.getResolutionOmittedModel(), null);
        String defaultModel = IdentityResolver.effectiveDefaultModel(key, org);
        String defaultSource = blank(key.getDefaultModel()) ? (defaultModel == null ? SOURCE_NONE : SOURCE_TENANT)
                : SOURCE_KEY;
        String tenantDefault = org == null || blank(org.getDefaultModel()) ? null : org.getDefaultModel();
        return new KeyResolutionResponse(key.getId(),
                new Field(key.getDefaultModel(), defaultModel, defaultSource, tenantDefault),
                new Field(key.getResolutionOmittedModel(), effective.omittedModel().wireName(),
                        ResolutionPolicy.readsOmittedModel(key.getResolutionOmittedModel()) ? SOURCE_KEY : SOURCE_GATEWAY,
                        gateway.omittedModel().wireName()),
                new Field(key.getResolutionUnknownModel(), effective.unknownModel().wireName(),
                        ResolutionPolicy.readsUnknownModel(key.getResolutionUnknownModel()) ? SOURCE_KEY : SOURCE_GATEWAY,
                        gateway.unknownModel().wireName()),
                new Field(key.getResolutionOnDenied(), effective.onDenied().wireName(),
                        ResolutionPolicy.readsOnDenied(key.getResolutionOnDenied()) ? SOURCE_KEY : SOURCE_GATEWAY,
                        gateway.onDenied().wireName()),
                key.getFallbackMode(), key.getRoutePreference(), key.getSuccessorInheritsAllowlist(),
                org == null ? null : org.getDefaultModel());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
