package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.CountRules;
import dev.pointsman.gateway.guardrail.settings.GuardrailResolver;
import dev.pointsman.gateway.guardrail.settings.GuardrailSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE PIN THAT WOULD HAVE CAUGHT THE ORIGINAL DEFECT: a tenant enables a count rule with a
 * ceiling, and content over that ceiling is actually blocked.
 *
 * <p>DeterministicPack1RulesTest already covers a tenant tightening against a SET global (100
 * clamped to 10). The gap it leaves is the shipped default, where the global is UNSET - which is
 * the configuration every installation starts in.
 *
 * <p>Before the unset sentinel, the shipped global default of {@code max = 0} (which means NO
 * CEILING for these rules) was minned against the tenant's 4000 and resolved to 0, so the rule
 * was enabled, evaluated on every request, and could never fire. Every existing test passed
 * throughout, because none of them combined a tenant ceiling with the shipped default.
 */
class CountRuleTenantCeilingTest {

    private static final UUID ORG = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private GuardrailResolver resolverWithTenantMax(int tenantMax) {
        var globalRepo = mock(GuardrailSettingRepository.class);
        var g = new GuardrailSetting("char-count", true, "enforce", Map.of("min", 0, "max", 0));
        g.setTenantPolicy("tighten_only");
        when(globalRepo.findAll()).thenReturn(List.of(g));
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();

        var tenantRepo = mock(GuardrailTenantSettingRepository.class);
        when(tenantRepo.findAll()).thenReturn(List.of(new GuardrailTenantSetting(
                ORG, "char-count", true, "enforce", Map.of("max", tenantMax))));
        var tenant = new GuardrailTenantSettings(tenantRepo);
        tenant.reload();
        return new GuardrailResolver(settings, tenant);
    }

    private static GuardrailContext ctx(String content) {
        return new GuardrailContext(Stage.INPUT,
                new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", content)),
                        256, 0.5, false),
                null, ORG.toString());
    }

    @Test
    @DisplayName("a tenant ceiling over the shipped unset default actually fires - content above it is blocked")
    void tenantCeilingOverUnsetGlobalActuallyBlocks() {
        AbstractGuardrail rule = new CountRules.CharCountRule(
                new CountRules.CharCountProperties(true, "enforce", 0, 0));   // shipped default: max unset
        rule.setGuardrailSettings(resolverWithTenantMaxSettings());
        rule.setGuardrailResolver(resolverWithTenantMax(20));

        assertThat(rule.inspect(ctx("short")))
                .as("under the tenant ceiling: allowed")
                .isInstanceOf(GuardrailDecision.Allow.class);

        assertThat(rule.inspect(ctx("x".repeat(50))))
                .as("over the tenant ceiling of 20: BLOCKED - this is the assertion the defect broke")
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    /**
     * THE STRUCTURAL PIN, and the valuable one: every rule that declares a MIN clamp also
     * declares whether that param has an unset marker, and the projection and the resolver read
     * BOTH declarations from the same place. A rule the projection has never heard of therefore
     * composes correctly the day it lands, with no edit to the projection - which is the property
     * that stops finding 4 recurring when a seventh rule arrives.
     *
     * <p>Asserted over the DECLARATIONS rather than over a list of today's rule names, because a
     * pin that enumerates rule names is the frozen map again, one layer down.
     */
    @Test
    @DisplayName("a MIN-clamped param states what absence looks like, so no reader has to guess")
    void everyMinClampedParamDeclaresItsUnsetRepresentation() {
        var countRule = new CountRules.CharCountRule(
                new CountRules.CharCountProperties(true, "enforce", 0, 0));
        var minParams = countRule.paramDescriptors().stream()
                .filter(d -> d.clamp() == ParamDescriptor.Clamp.MIN)
                .toList();

        assertThat(minParams).as("the count rules clamp their max by MIN").isNotEmpty();
        assertThat(minParams)
                .as("a MIN-clamped param whose 0 means 'no ceiling' must SAY so, or the clamp "
                        + "resolves every tenant ceiling to unlimited")
                .allSatisfy(d -> assertThat(d.unsetValue())
                        .as("param: " + d.name())
                        .isEqualTo(0));

        assertThat(ParamDescriptor.unsetOf(countRule.paramDescriptors(), "max"))
                .as("the shared reader both the resolver and the projection use")
                .isEqualTo(0);
        assertThat(ParamDescriptor.unsetOf(countRule.paramDescriptors(), "nonexistent"))
                .as("an unknown param has no sentinel - every value is a value")
                .isNull();
    }

    private GuardrailSettings resolverWithTenantMaxSettings() {
        var globalRepo = mock(GuardrailSettingRepository.class);
        var g = new GuardrailSetting("char-count", true, "enforce", Map.of("min", 0, "max", 0));
        when(globalRepo.findAll()).thenReturn(List.of(g));
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();
        return settings;
    }
}
