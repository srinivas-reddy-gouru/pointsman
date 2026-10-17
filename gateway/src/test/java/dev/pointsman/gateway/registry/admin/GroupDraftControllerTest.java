package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GroupDraftControllerTest {
    final RegistryModelRepository rows = mock(RegistryModelRepository.class);
    final RegistryProviderRepository providers = mock(RegistryProviderRepository.class);
    final ModelRegistry registry = mock(ModelRegistry.class);
    final ControlPlaneAuthz authz = mock(ControlPlaneAuthz.class);
    final RoutingProperties routing = mock(RoutingProperties.class);
    final GroupDraftController controller = new GroupDraftController(rows, providers, routing, registry, authz);
    GroupDraftControllerTest() {
        when(routing.groups()).thenReturn(Map.of());
        var snapshot = mock(RegistrySnapshot.class);
        when(snapshot.models()).thenReturn(Map.of()); when(snapshot.aliases()).thenReturn(Map.of());
        when(registry.snapshot()).thenReturn(snapshot);
    }
    @Test void hiddenMissingMemberAndInvalidRuleBlockWholeDraft() {
        var ids = java.util.stream.IntStream.range(0, 60).mapToObj(i -> new GroupDraftController.Member(UUID.randomUUID(), "1")).toList();
        var result = controller.validate(new GroupDraftController.Draft("sample", "bandit", "cost", "#broken[", "missing", ids));
        assertThat(result.errors()).contains("A selected provider/model is missing or disabled", "Invalid condition syntax", "Choose an existing, different fallback group");
        verify(rows).findAllById(new LinkedHashSet<>(ids.stream().map(GroupDraftController.Member::modelId).toList()));
        verify(rows, never()).findAll(); verify(providers, never()).findAll();
    }
    @Test void validatesCompleteWeightsDuplicatesAndObjective() {
        UUID id = UUID.randomUUID();
        var result = controller.validate(new GroupDraftController.Draft("sample", "priority", "cost", "", "", List.of(
                new GroupDraftController.Member(id, "2147483647"), new GroupDraftController.Member(id, "1"))));
        assertThat(result.errors()).contains("Each model can appear only once", "Invalid objective", "The total weight exceeds the gateway integer range");
    }
    @Test void boundsReadRequestsAndRejectsNullReferences() {
        assertThatThrownBy(() -> controller.references(Collections.nCopies(1001, UUID.randomUUID()))).hasMessageContaining("1000");
        assertThatThrownBy(() -> controller.references(Arrays.asList((UUID) null))).hasMessageContaining("non-null");
        verifyNoInteractions(rows, providers);
    }
    @Test void authorizationRunsBeforeRegistryReads() {
        doThrow(new org.springframework.security.access.AccessDeniedException("denied")).when(authz)
                .requireAtLeast(anyString(), any(), isNull(), any(), anyBoolean());
        assertThatThrownBy(() -> controller.references(List.of(UUID.randomUUID()))).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        verifyNoInteractions(rows, providers, registry);
    }
}
