package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.core.policy.*;
import dev.pointsman.gateway.registry.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CatalogAllowSetReaderTest {
    @Test void discoveryUsesTheSameTreeSwitchAndProjectionGapFallbackAsAdmission() {
        var calculator=new EffectiveAllowSetCalculator(true);
        var tree=mock(AllowSetShadow.class);
        var org=UUID.randomUUID();
        var chain=new IdentityBundle(null,true,org,null,null,IdentityBundle.Limits.NONE,IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE,IdentityBundle.Limits.NONE,AllowPolicy.inherit(),AllowPolicy.inherit(),
                AllowPolicy.inherit(),new AllowPolicy.Explicit(Set.of("m1")),null,null,null,null);
        var m1=new RegistrySnapshot.ModelEntry("p","m1",null,null,null,null,Map.of(),null,null,List.of(),Lifecycle.ACTIVE,null,null,null,null);
        var m2=new RegistrySnapshot.ModelEntry("p","m2",null,null,null,null,Map.of(),null,null,List.of(),Lifecycle.ACTIVE,null,null,null,null);
        var snapshot=new RegistrySnapshot(1,Map.of("m1",m1,"m2",m2),Map.of(),Map.of(),Map.of());
        var effective=PolicyComposer.intersect(List.of(new PolicyValue(UUID.randomUUID(),org,PolicySubject.SCOPE,null,PolicyKey.ALLOWED_MODELS,Set.of("m2"))));
        when(tree.compose(eq(chain),any())).thenReturn(new AllowSetShadow.Composition(effective,List.of()));
        assertThat(new CatalogAllowSetReader(calculator,tree,false).read(chain,snapshot).modelIds()).containsExactly("m1");
        var reader=new CatalogAllowSetReader(calculator,tree,true);
        assertThat(reader.read(chain,snapshot).modelIds()).containsExactly("m2");
        when(tree.compose(eq(chain),any())).thenReturn(new AllowSetShadow.Composition(effective,List.of(new AllowSetShadow.Verdict("no_data","org",null,null))));
        assertThat(reader.read(chain,snapshot).modelIds()).containsExactly("m1");
        when(tree.compose(eq(chain),any())).thenThrow(new IllegalStateException("synthetic projection read failure"));
        assertThat(reader.read(chain,snapshot).modelIds()).containsExactly("m1");
    }
}
