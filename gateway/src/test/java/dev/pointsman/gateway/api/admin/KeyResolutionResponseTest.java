package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.routing.ResolutionPolicy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The key resolution read (16 Oct 2026) reports per field what requests get and where it comes from, through the request
 * path's own precedence. M-RESOLUTION-SOURCE: a key value wins over the tenant's (default model) or the gateway's
 * (the three policies); nothing stored, or an unreadable value, is the next level's. Mutation: swap the default-model
 * precedence in IdentityResolver.effectiveDefaultModel, or report "key" for an unreadable stored value: red.
 */
class KeyResolutionResponseTest {

    static final ResolutionPolicy GATEWAY = new ResolutionPolicy(ResolutionPolicy.UnknownModel.RESOLVE_ONLY,
            ResolutionPolicy.OnDenied.REJECT, null, ResolutionPolicy.OmittedModel.ROUTE);

    static ApiKey key() {
        return new ApiKey("h", "p", KeyKind.SERVICE, null);
    }

    static Organization org(String defaultModel) {
        Organization o = new Organization("acme");
        o.setDefaultModel(defaultModel);
        return o;
    }

    @Test
    void nothingStoredFollowsTheTenantDefaultAndTheGatewaySettings() {
        KeyResolutionResponse r = KeyResolutionResponse.of(key(), org("tenant-model"), GATEWAY);
        assertThat(r.defaultModel()).isEqualTo(new KeyResolutionResponse.Field(null, "tenant-model", "tenant", "tenant-model"));
        assertThat(r.omittedModel()).isEqualTo(new KeyResolutionResponse.Field(null, "route", "gateway", "route"));
        assertThat(r.unknownModel()).isEqualTo(new KeyResolutionResponse.Field(null, "resolve-only", "gateway", "resolve-only"));
        assertThat(r.onDenied()).isEqualTo(new KeyResolutionResponse.Field(null, "reject", "gateway", "reject"));
        assertThat(r.tenantDefaultModel()).isEqualTo("tenant-model");
    }

    @Test
    void aKeyValueWinsAndTheOtherWriteFieldsAreReportedForTheFullReplace() {
        ApiKey k = key();
        k.setDefaultModel("key-model");
        k.setResolutionOmittedModel("refuse");
        k.setResolutionUnknownModel("reject");
        k.setResolutionOnDenied("substitute");
        k.setFallbackMode("consistency");
        k.setRoutePreference("cheapest");
        k.setSuccessorInheritsAllowlist(false);
        KeyResolutionResponse r = KeyResolutionResponse.of(k, org("tenant-model"), GATEWAY);
        assertThat(r.defaultModel()).isEqualTo(new KeyResolutionResponse.Field("key-model", "key-model", "key", "tenant-model"));
        assertThat(r.omittedModel()).isEqualTo(new KeyResolutionResponse.Field("refuse", "refuse", "key", "route"));
        assertThat(r.unknownModel()).isEqualTo(new KeyResolutionResponse.Field("reject", "reject", "key", "resolve-only"));
        assertThat(r.onDenied()).isEqualTo(new KeyResolutionResponse.Field("substitute", "substitute", "key", "reject"));
        assertThat(r.fallbackMode()).isEqualTo("consistency");
        assertThat(r.routePreference()).isEqualTo("cheapest");
        assertThat(r.successorInheritsAllowlist()).isFalse();
    }

    @Test
    void noTenantDefaultIsNoneAndAnUnreadableStoredValueIsTheGatewaysNotTheKeys() {
        ApiKey k = key();
        k.setResolutionUnknownModel("resolve-onyl");
        KeyResolutionResponse r = KeyResolutionResponse.of(k, org(null), GATEWAY);
        assertThat(r.defaultModel()).isEqualTo(new KeyResolutionResponse.Field(null, null, "none", null));
        assertThat(r.unknownModel()).isEqualTo(new KeyResolutionResponse.Field("resolve-onyl", "resolve-only", "gateway", "resolve-only"));
        assertThat(KeyResolutionResponse.of(key(), null, GATEWAY).defaultModel().source()).isEqualTo("none");
    }

    @Test
    void theReadAndTheRequestPathAgreeBecauseTheyShareOneFunction() {
        for (String omitted : new String[] {null, "route", "refuse", "bogus"}) {
            for (ResolutionPolicy.OmittedModel global : ResolutionPolicy.OmittedModel.values()) {
                ResolutionPolicy gw = new ResolutionPolicy(ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED,
                        ResolutionPolicy.OnDenied.REJECT, null, global);
                ApiKey k = key();
                k.setResolutionOmittedModel(omitted);
                String read = KeyResolutionResponse.of(k, null, gw).omittedModel().effective();
                String served = ResolutionPolicy.effective(gw.unknownModel(), gw.onDenied(), global,
                        TestBundles.omittedModel(omitted), null).omittedModel().wireName();
                assertThat(read).as("stored %s under gateway %s", omitted, global).isEqualTo(served);
            }
        }
    }
}
