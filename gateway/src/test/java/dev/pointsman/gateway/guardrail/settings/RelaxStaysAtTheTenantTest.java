package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE RELAX INDEX PIN - the one this arc deferred until a group row became creatable, owed by the
 * commit that made it so. The ruling: where the operator's policy lets a TENANT loosen
 * ({@code tenant_may_relax}), that permission stays AT THE TENANT; a group may only tighten,
 * whatever the policy says.
 *
 * <p>The resolver now keys relax on the LEVEL KIND rather than the walk index, and that change is
 * itself the ruling: under the old {@code index == 0} form, a group-only fold sat at index 0 and
 * inherited the tenant's relax right, and a two-row fold was order-INDISTINGUISHABLE (every
 * tighten operator is commutative, and relax discards the same global either way) - which is
 * exactly why the reverse-walk mutation survived every earlier pin. Kind-keyed, the fold is
 * order-dependent precisely where the ruling needs it: root-first, the tenant's relax applies
 * FIRST and the group tightens what remains; a reversed walk would apply the tenant's relax LAST
 * and discard the group's tightening. {@link #groupTighteningSurvivesTheTenantsRelaxation} is the
 * pin that mutation reddens.
 */
class RelaxStaysAtTheTenantTest {

    private static final UUID ORG = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID APP = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final ScopePath GROUP_PATH = ScopePathShadow.derive(APP, ORG).path();

    /** A resolver whose global carries {@code tenant_may_relax} for the rule, with the given rows. */
    private static GuardrailResolver relaxed(String rule, GuardrailTenantSetting... rows) {
        var globalRepo = mock(GuardrailSettingRepository.class);
        var g = new GuardrailSetting(rule, true, "enforce", Map.of());
        g.setTenantPolicy("tenant_may_relax");
        when(globalRepo.findAll()).thenReturn(List.of(g));
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();

        var tenantRepo = mock(GuardrailTenantSettingRepository.class);
        when(tenantRepo.findAll()).thenReturn(List.of(rows));
        var tenant = new GuardrailTenantSettings(tenantRepo);
        tenant.reload();
        return new GuardrailResolver(settings, tenant);
    }

    @Test
    @DisplayName("a TENANT row may loosen through the walk - the operator opted this rule into tenant autonomy")
    void tenantMayLoosenThroughTheWalk() {
        var r = relaxed("max-messages",
                new GuardrailTenantSetting(ORG, "max-messages", true, "enforce", Map.of("max", 500)));

        assertThat(r.effectiveIntParamAt("max-messages", "max", 100, GROUP_PATH, null))
                .as("global 100, tenant 500, relax policy: the tenant's loosening applies")
                .isEqualTo(500);
    }

    @Test
    @DisplayName("a GROUP row may NOT loosen - even under the relax policy, even as the only row")
    void groupMayNotLoosen() {
        // both rows: the group's 800 is a loosening attempt over the relaxed tenant's 500
        var both = relaxed("max-messages",
                new GuardrailTenantSetting(ORG, "max-messages", true, "enforce", Map.of("max", 500)),
                new GuardrailTenantSetting(ORG, APP, "max-messages", true, "enforce", Map.of("max", 800)));
        assertThat(both.effectiveIntParamAt("max-messages", "max", 100, GROUP_PATH, null))
                .as("the group's 800 cannot loosen the tenant's 500 - relax stays at the tenant")
                .isEqualTo(500);

        // group-only: under the OLD index-based rule this fold's index 0 was the group, and the
        // group inherited the tenant's relax right - 800 would have won over the global 100
        var groupOnly = relaxed("max-messages",
                new GuardrailTenantSetting(ORG, APP, "max-messages", true, "enforce", Map.of("max", 800)));
        assertThat(groupOnly.effectiveIntParamAt("max-messages", "max", 100, GROUP_PATH, null))
                .as("a group-only row gets no relax right: the operator granted it to the TENANT")
                .isEqualTo(100);

        // and the same line for mode: a group cannot downgrade enforce to monitor under relax
        var modeOnly = relaxed("pii",
                new GuardrailTenantSetting(ORG, APP, "pii", true, "monitor", Map.of()));
        assertThat(modeOnly.effectiveModeAt(
                        new dev.pointsman.gateway.guardrail.AbstractGuardrail(true, GuardrailMode.ENFORCE) {
                            @Override public String name() { return "pii"; }
                            @Override public java.util.Set<dev.pointsman.gateway.guardrail.Stage> stages() {
                                return java.util.Set.of(dev.pointsman.gateway.guardrail.Stage.INPUT);
                            }
                            @Override public dev.pointsman.gateway.guardrail.GuardrailDecision inspect(
                                    dev.pointsman.gateway.guardrail.GuardrailContext ctx) {
                                return dev.pointsman.gateway.guardrail.GuardrailDecision.ALLOW;
                            }
                        }, GuardrailMode.ENFORCE, GROUP_PATH))
                .as("a group cannot downgrade the mode, relax policy or not")
                .isEqualTo(GuardrailMode.ENFORCE);
    }

    @Test
    @DisplayName("ORDER, pinned at last: the tenant relaxes FIRST, and the group tightens what remains")
    void groupTighteningSurvivesTheTenantsRelaxation() {
        // global 100, tenant relaxes to 500, group tightens to 200.
        // Root-first (correct): relax -> 500, then min(500, 200) = 200.
        // Reversed (the mutation that survived every earlier pin): min(100, 200) = 100 first,
        // then the tenant's relax arrives LAST and discards it -> 500. The group's tightening
        // would be silently erased by its own tenant's autonomy.
        var r = relaxed("max-messages",
                new GuardrailTenantSetting(ORG, "max-messages", true, "enforce", Map.of("max", 500)),
                new GuardrailTenantSetting(ORG, APP, "max-messages", true, "enforce", Map.of("max", 200)));

        assertThat(r.effectiveIntParamAt("max-messages", "max", 100, GROUP_PATH, null))
                .as("the group's tightening survives the tenant's relaxation - reverse the walk "
                        + "and this reads 500")
                .isEqualTo(200);
    }
}
