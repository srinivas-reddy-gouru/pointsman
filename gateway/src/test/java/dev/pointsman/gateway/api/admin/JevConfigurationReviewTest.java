package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.jev.JevProperties;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The Jev review validates complete rankings against the models routing can actually use (integration, 17 Oct 2026):
 * the published registry snapshot - enabled rows of enabled providers - instead of the control-plane tables, which the
 * request side must not touch (PlaneBoundaryTest). Same answer as the repository query it replaced.
 */
class JevConfigurationReviewTest {

    static RegistrySnapshot.ModelEntry model(String provider, String id) {
        return new RegistrySnapshot.ModelEntry(provider, id, null, null, 128_000, null, Map.of(), null, null, List.of(),
                null, null, null, null, null, null, null, null, null);
    }

    static RegistrySnapshot.ProviderEntry provider(String name, boolean enabled) {
        return new RegistrySnapshot.ProviderEntry(name, "openai_compatible", "http://127.0.0.1:9/v1", Map.of(), Map.of(),
                1000, enabled, "env:NONE", false);
    }

    @SuppressWarnings("unchecked")
    JevConfigurationController controller(UUID org) {
        ObjectProvider<JevProperties> holders = mock(ObjectProvider.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(new RegistrySnapshot(7,
                Map.of("m-on", model("p-on", "m-on"), "m-off-provider", model("p-off", "m-off-provider")), Map.of(),
                Map.of(), Map.of("p-on", provider("p-on", true), "p-off", provider("p-off", false))));
        OrganizationRepository orgs = mock(OrganizationRepository.class);
        when(orgs.findAllById(any())).thenReturn(List.of(new Organization("jev-review")));
        return new JevConfigurationController(holders, new MockEnvironment(), new ObjectMapper(),
                mock(ControlPlaneAuthz.class), registry, orgs);
    }

    static JevConfigurationController.Draft draft(JevConfigurationController.Baseline base, UUID org, String model) {
        var s = base.settings();
        var settings = new JevConfigurationController.Settings(s.enabled(), s.endpoint(), s.model(), s.timeoutMs(),
                s.connectTimeoutMs(), s.maxConcurrent(), s.requestsPerMinute(), s.maxCallsPerProcess(), s.breakerFailures(),
                s.breakerOpenMs(), s.maxInputCharacters(), s.maxMessages(), s.maxRequestBytes(), s.maxResponseBytes(),
                s.minimumConfidence(), s.probabilityTolerance(), Set.of(org.toString()), Map.of("code", List.of(model)));
        return new JevConfigurationController.Draft(base.revision(), settings, false);
    }

    @Test
    void aRankingOfAnEnabledModelOnAnEnabledProviderIsReviewed() {
        UUID org = UUID.randomUUID();
        var c = controller(org);
        var reviewed = c.review(draft(c.read(), org, "m-on"));
        assertThat(reviewed.changes()).containsKeys("allowed-tenants", "task-models");
    }

    @Test
    void anUnknownModelAndAModelWhoseProviderIsDisabledAreRefused() {
        UUID org = UUID.randomUUID();
        var c = controller(org);
        for (String model : List.of("m-unknown", "m-off-provider")) {
            assertThatThrownBy(() -> c.review(draft(c.read(), org, model)))
                    .as(model).isInstanceOf(AdminException.class)
                    .hasMessageContaining("Unknown or unavailable model");
        }
    }
}
