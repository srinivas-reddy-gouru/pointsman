package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COMMIT 7's RUNTIME CONSEQUENCE, pinned at the one place both layers share.
 *
 * <p>{@code PipelineContext.violation} is the single Gate-2 predicate — the E(r) filter and the
 * pre-dispatch assertion both call it, so pinning it here pins both. From the flip onward a
 * tools-bearing request requires {@code Feature.TOOLS}, and a model whose row does not declare it
 * is excluded.
 *
 * <p><b>The exclusion is the feature.</b> The alternative is a model silently answering a tools
 * request without the tools — a plausible-looking answer to a question the caller did not ask —
 * and a refusal that names the missing capability beats that every time. The capability machinery
 * was built, pinned, and load-bearing for nothing until this commit; this is its first real input.
 */
class ToolCapabilityGateTest {

    private static RegistrySnapshot.ModelEntry model(String id, Map<String, Object> capabilities) {
        return new RegistrySnapshot.ModelEntry("openai", id, null, null, null, null,
                capabilities, null, null, List.of());
    }

    private static PipelineContext contextRequiring(Requirements requirements) {
        RegistrySnapshot snapshot = new RegistrySnapshot(1L,
                Map.of("tool-capable", model("tool-capable", Map.of("features", List.of("tools"))),
                       "text-only", model("text-only", Map.of())),
                Map.of(), List.of(), Map.of(), Map.of());
        var allowSet = new EffectiveAllowSetCalculator(true).compute(
                TestBundles.bundle(null, true, null, null, null,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null),
                snapshot);
        return new PipelineContext(snapshot, allowSet, requirements,
                new ResolutionOutcome.Target("tool-capable", ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure("tool-capable", "tool-capable",
                                List.of(ResolutionOutcome.Reason.EXACT))));
    }

    private static Requirements toolsRequired() {
        return new Requirements(Set.of(), true, false, false, 0L, null);
    }

    @Test
    @DisplayName("a tools request routes to a model that declares the capability")
    void aDeclaringModelIsEligible() {
        PipelineContext ctx = contextRequiring(toolsRequired());

        assertThat(ctx.eligible("tool-capable"))
                .as("the whole arc exists so this is true")
                .isTrue();
        assertThat(ctx.violation("tool-capable")).isNull();
    }

    @Test
    @DisplayName("a tools request is refused by a model with no such claim, NAMING the capability")
    void aNonDeclaringModelIsExcludedAndSaysWhy() {
        PipelineContext ctx = contextRequiring(toolsRequired());

        assertThat(ctx.eligible("text-only"))
                .as("a capability not claimed is a capability not had - the model leaves E(r)")
                .isFalse();
        assertThat(ctx.violation("text-only"))
                .as("a fired gate must say WHY, and the missing capability has to be NAMED or the "
                        + "operator cannot tell a misconfigured row from a genuinely incapable model")
                .contains("requires(r)")
                .containsIgnoringCase("tools");
    }

    @Test
    @DisplayName("without tools requested, the same text-only model is perfectly eligible")
    void theExclusionIsScopedToToolsRequests() {
        PipelineContext ctx = contextRequiring(Requirements.none());

        assertThat(ctx.eligible("text-only"))
                .as("the flip must not narrow ordinary traffic - every existing caller keeps every "
                        + "model it had before")
                .isTrue();
        assertThat(ctx.eligible("tool-capable")).isTrue();
    }
}
