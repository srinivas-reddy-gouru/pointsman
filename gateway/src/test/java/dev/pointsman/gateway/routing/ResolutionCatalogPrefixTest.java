package dev.pointsman.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * v1 qualification gate 6 (Q06.10, 25 September 2026): the version-suffix PREFIX rung exists so a dated or typo'd name
 * ({@code gpt-4o-2024-08-06}) reaches the model it names. It ran before the question "is this name itself a real catalog
 * model?", so a key allowed only {@code gpt-4o} that asked for the real, different {@code gpt-4o-mini} was served - and
 * billed as - {@code gpt-4o}, silently apart from a header. Measured in the integrated smoke: a key allowed only
 * {@code gpt-smoke} asked for the registered {@code gpt-smoke-b} and got 200 from {@code gpt-smoke} (PREFIX). A real
 * catalog model outside the key's allow set is a permission event (403), never a prefix substitution.
 */
class ResolutionCatalogPrefixTest {

    private final RoutingProperties routing = mock(RoutingProperties.class);
    private final RegistrySnapshot snapshot = mock(RegistrySnapshot.class);
    private final EffectiveAllowSet allowSet = mock(EffectiveAllowSet.class);
    private final ModelResolver resolver;

    @SuppressWarnings("unchecked")
    ResolutionCatalogPrefixTest() {
        ObjectProvider<SemanticGroupRouter> semantic = mock(ObjectProvider.class);
        when(routing.groups()).thenReturn(Map.of());
        resolver = new ModelResolver(routing, mock(CandidateResolver.class), semantic, new SimpleMeterRegistry());
        RegistrySnapshot.ModelEntry allowed = entry();
        RegistrySnapshot.ModelEntry other = entry();
        when(snapshot.models()).thenReturn(Map.of("gpt-4o", allowed, "gpt-4o-mini", other));
        when(snapshot.aliases()).thenReturn(Map.of());
        when(allowSet.modelIds()).thenReturn(new TreeSet<>(Set.of("gpt-4o")));
        when(allowSet.contains("gpt-4o")).thenReturn(true);
    }

    private static RegistrySnapshot.ModelEntry entry() {
        RegistrySnapshot.ModelEntry entry = mock(RegistrySnapshot.ModelEntry.class);
        var vector = mock(dev.pointsman.gateway.registry.CapabilityVector.class);
        when(vector.satisfies(any())).thenReturn(true);
        when(entry.capabilityVector()).thenReturn(vector);
        return entry;
    }

    private ResolutionOutcome resolve(String requested) {
        return resolver.resolve(new ModelResolver.RawModel(requested, null, null), Requirements.none(), allowSet, snapshot,
                new ResolutionPolicy(ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED, ResolutionPolicy.OnDenied.REJECT, null));
    }

    @Test
    void aRealCatalogModelOutsideTheAllowSetIsDeniedNotServedAsItsPrefix() {
        assertThat(resolve("gpt-4o-mini")).isInstanceOf(ResolutionOutcome.Denied.class);
    }

    @Test
    void aDatedNameThatIsNotACatalogModelStillResolvesByPrefix() {
        ResolutionOutcome outcome = resolve("gpt-4o-2024-08-06");
        assertThat(outcome).isInstanceOf(ResolutionOutcome.Target.class);
        ResolutionOutcome.Target target = (ResolutionOutcome.Target) outcome;
        assertThat(target.modelId()).isEqualTo("gpt-4o");
        assertThat(target.reason()).isEqualTo(ResolutionOutcome.Reason.PREFIX);
    }
}
