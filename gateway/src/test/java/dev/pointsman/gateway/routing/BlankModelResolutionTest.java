package dev.pointsman.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * An ABSENT model and an UNKNOWN name are different questions (pinned 16 Oct 2026, after the documentation said the
 * strict policies refuse both). No model means "choose for me": the blank flow serves it under every policy - the key's
 * default, then semantic group match, then the smart tier, then the cheapest allowed model, always inside the key's
 * allowed set and disclosed. An unknown name is refused by resolve-only and reject, and served only by
 * fallback-to-allowed.
 */
class BlankModelResolutionTest {

    private final RoutingProperties routing = mock(RoutingProperties.class);
    private final RegistrySnapshot snapshot = mock(RegistrySnapshot.class);
    private final EffectiveAllowSet allowSet = mock(EffectiveAllowSet.class);
    private final ModelResolver resolver;

    @SuppressWarnings("unchecked")
    BlankModelResolutionTest() {
        ObjectProvider<SemanticGroupRouter> semantic = mock(ObjectProvider.class);
        when(routing.groups()).thenReturn(Map.of());
        resolver = new ModelResolver(routing, mock(CandidateResolver.class), semantic, new SimpleMeterRegistry());
        RegistrySnapshot.ModelEntry e = mock(RegistrySnapshot.ModelEntry.class);
        var vector = mock(dev.pointsman.gateway.registry.CapabilityVector.class);
        when(vector.satisfies(any())).thenReturn(true);
        when(e.capabilityVector()).thenReturn(vector);
        when(e.inputPer1k()).thenReturn(new BigDecimal("0.001"));
        when(e.outputPer1k()).thenReturn(new BigDecimal("0.002"));
        when(snapshot.models()).thenReturn(Map.of("m-allowed", e));
        when(snapshot.aliases()).thenReturn(Map.of());
        when(snapshot.entry("m-allowed")).thenReturn(e);
        when(snapshot.cost(any(), any(Integer.class), any(Integer.class))).thenReturn(BigDecimal.ONE);
        when(allowSet.modelIds()).thenReturn(new TreeSet<>(Set.of("m-allowed")));
        when(allowSet.contains("m-allowed")).thenReturn(true);
    }

    private ResolutionOutcome resolve(String requested, ResolutionPolicy.UnknownModel mode) {
        return resolver.resolve(new ModelResolver.RawModel(requested, null, null), Requirements.none(), allowSet, snapshot,
                new ResolutionPolicy(mode, ResolutionPolicy.OnDenied.REJECT, null));
    }

    @Test
    void anAbsentModelIsServedFromTheBlankFlowUnderEveryPolicy() {
        for (ResolutionPolicy.UnknownModel mode : ResolutionPolicy.UnknownModel.values()) {
            assertThat(resolve("", mode)).as("no model under %s", mode).isInstanceOf(ResolutionOutcome.Target.class);
            assertThat(resolve(null, mode)).as("null model under %s", mode).isInstanceOf(ResolutionOutcome.Target.class);
        }
    }

    private ResolutionOutcome resolve(String requested, ResolutionPolicy.UnknownModel mode,
                                      ResolutionPolicy.OmittedModel omitted) {
        return resolver.resolve(new ModelResolver.RawModel(requested, null, null), Requirements.none(), allowSet, snapshot,
                new ResolutionPolicy(mode, ResolutionPolicy.OnDenied.REJECT, null, omitted));
    }

    @Test
    void omittedModelRefuseFailsFastAndRouteIsTheDefault() {
        for (ResolutionPolicy.UnknownModel mode : ResolutionPolicy.UnknownModel.values()) {
            ResolutionOutcome refused = resolve("", mode, ResolutionPolicy.OmittedModel.REFUSE);
            assertThat(refused).isInstanceOf(ResolutionOutcome.UnservableStrict.class);
            assertThat(((ResolutionOutcome.UnservableStrict) refused).requested()).isEmpty();
            assertThat(resolve(null, mode, ResolutionPolicy.OmittedModel.REFUSE))
                    .isInstanceOf(ResolutionOutcome.UnservableStrict.class);
            assertThat(resolve("", mode, ResolutionPolicy.OmittedModel.ROUTE)).isInstanceOf(ResolutionOutcome.Target.class);
            // refuse changes nothing for a named model
            assertThat(resolve("m-allowed", mode, ResolutionPolicy.OmittedModel.REFUSE))
                    .isInstanceOf(ResolutionOutcome.Target.class);
        }
        assertThat(new ResolutionPolicy(ResolutionPolicy.UnknownModel.RESOLVE_ONLY, ResolutionPolicy.OnDenied.REJECT, null)
                .omittedModel()).isEqualTo(ResolutionPolicy.OmittedModel.ROUTE);
        assertThat(ResolutionPolicy.OmittedModel.parse("")).isEqualTo(ResolutionPolicy.OmittedModel.ROUTE);
        assertThat(ResolutionPolicy.OmittedModel.parse(" Refuse ")).isEqualTo(ResolutionPolicy.OmittedModel.REFUSE);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ResolutionPolicy.OmittedModel.parse("reject"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("route or refuse");
    }

    @Test
    void theFailFastRefusalIsATyped400ModelRequired() {
        var e = dev.pointsman.gateway.exception.MissingModelException.required();
        assertThat(e.getHttpStatus()).isEqualTo(400);
        assertThat(e.getCode()).isEqualTo("model_required");
        assertThat(e.isRetryable()).isFalse();
    }

    @Test
    void anUnknownNameIsRefusedUnderTheStrictPoliciesAndServedOnlyUnderFallback() {
        assertThat(resolve("no-such-model", ResolutionPolicy.UnknownModel.RESOLVE_ONLY))
                .isInstanceOf(ResolutionOutcome.UnservableStrict.class);
        assertThat(resolve("no-such-model", ResolutionPolicy.UnknownModel.REJECT))
                .isInstanceOf(ResolutionOutcome.UnservableStrict.class);
        assertThat(resolve("no-such-model", ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED))
                .isInstanceOf(ResolutionOutcome.Target.class);
    }

    @Test
    void aKeysOmittedModelOverrideWinsOverTheGlobalSettingAndAnUnreadableOneFallsBackToIt() {
        var route = ResolutionPolicy.OmittedModel.ROUTE;
        var refuse = ResolutionPolicy.OmittedModel.REFUSE;
        var unknown = ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED;
        var denied = ResolutionPolicy.OnDenied.REJECT;
        assertThat(ResolutionPolicy.effective(unknown, denied, route, bundle("refuse"), null).omittedModel()).isEqualTo(refuse);
        assertThat(ResolutionPolicy.effective(unknown, denied, refuse, bundle("route"), null).omittedModel()).isEqualTo(route);
        assertThat(ResolutionPolicy.effective(unknown, denied, refuse, bundle(null), null).omittedModel()).isEqualTo(refuse);
        assertThat(ResolutionPolicy.effective(unknown, denied, route, bundle("nonsense"), null).omittedModel()).isEqualTo(route);
        assertThat(ResolutionPolicy.effective(unknown, denied, refuse, null, null).omittedModel()).isEqualTo(refuse);
    }

    private static dev.pointsman.gateway.identity.IdentityBundle bundle(String omitted) {
        return dev.pointsman.gateway.identity.TestBundles.omittedModel(omitted);
    }
}
