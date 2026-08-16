package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P5c — THE security core. The clamp ({@link GuardrailResolver}) is the single chokepoint where the
 * restrict-only invariant lives, and it holds at RESOLVE time — even a validated-but-loosening
 * tenant row cannot loosen the effective rule.
 *
 * <ul>
 *   <li><b>M-NO-LOOSEN</b> (the hardest pin in the project): across EVERY facet, no tenant row
 *       produces an effective rule looser than the global floor. Property-style over the matrix.
 *       Mutation: any facet's clamp uses the tenant value ungated → red.</li>
 *   <li><b>M-LOCKED-IGNORED</b>: policy=locked → the tenant row is inert, effective = global.</li>
 *   <li><b>M-RELAX-SCOPED</b>: policy=tenant_may_relax → the clamp lifts for THAT rule; the tenant
 *       value wins (even looser). A sibling rule stays tighten_only.</li>
 *   <li><b>M-BOOT-FALLBACK</b>: no tenant row → pure global (P5b behavior).</li>
 * </ul>
 */
class GuardrailResolverTest {

    private static final UUID ORG = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String T = ORG.toString();

    /** Build a resolver whose global carries {@code policy} for the rule and whose tenant carries
     *  the given override (or none). */
    private GuardrailResolver resolver(String rule, String policy, GuardrailTenantSetting tenantRow) {
        var globalRepo = mock(GuardrailSettingRepository.class);
        var g = new GuardrailSetting(rule, false, "monitor", Map.of());
        g.setTenantPolicy(policy);
        when(globalRepo.findAll()).thenReturn(List.of(g));
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();

        var tenantRepo = mock(GuardrailTenantSettingRepository.class);
        when(tenantRepo.findAll()).thenReturn(tenantRow == null ? List.of() : List.of(tenantRow));
        var tenant = new GuardrailTenantSettings(tenantRepo);
        tenant.reload();
        return new GuardrailResolver(settings, tenant);
    }

    // ── the unset sentinel: an unset ceiling is the absence of a rule, not a grant ──

    /** All four quadrants of the ruled direction, with 0 declared as "not set". */
    @Test
    void unsetValuesAreSkippedAndTheMinimumOfWhatRemainsWins() {
        // tenant 4000 against an UNSET global -> 4000 (the defect: this used to resolve to 0)
        assertThat(resolver("char-count", "tighten_only", t("char-count", true, "enforce", Map.of("max", 4000)))
                .effectiveIntParam("char-count", "max", 0, T, 0)).isEqualTo(4000);

        // tenant LOOSER than a set global -> the global stands (loosening still refused)
        assertThat(resolver("char-count", "tighten_only", t("char-count", true, "enforce", Map.of("max", 4000)))
                .effectiveIntParam("char-count", "max", 2000, T, 0)).isEqualTo(2000);

        // tenant TIGHTER than a set global -> the tenant value stands
        assertThat(resolver("char-count", "tighten_only", t("char-count", true, "enforce", Map.of("max", 1000)))
                .effectiveIntParam("char-count", "max", 2000, T, 0)).isEqualTo(1000);

        // tenant UNSET against a set global -> the global stands
        assertThat(resolver("char-count", "tighten_only", t("char-count", true, "enforce", Map.of("max", 0)))
                .effectiveIntParam("char-count", "max", 2000, T, 0)).isEqualTo(2000);
    }

    /** Without a declared sentinel nothing changes: 0 is a real value and MIN is plain MIN. */
    @Test
    void aParamWithNoDeclaredSentinelKeepsPlainMinimum() {
        assertThat(resolver("max-response-tokens", "tighten_only",
                t("max-response-tokens", true, "enforce", Map.of("max", 4000)))
                .effectiveIntParam("max-response-tokens", "max", 0, T, null))
                .as("0 means block-all for this rule and must stay the strictest value")
                .isEqualTo(0);
    }

    private static GuardrailTenantSetting t(String rule, boolean enabled, String mode, Map<String, Object> params) {
        return new GuardrailTenantSetting(ORG, rule, enabled, mode, params);
    }

    /** A stub rule with a fixed name (the resolver only reads name()). */
    private static Guardrail rule(String name) {
        return new Guardrail() {
            @Override public String name() { return name; }
            @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
            @Override public GuardrailDecision inspect(GuardrailContext ctx) { return GuardrailDecision.ALLOW; }
        };
    }

    // ── M-NO-LOOSEN, the full facet matrix ──────────────────────────────────────

    @Test
    @DisplayName("M-NO-LOOSEN enabled: a tenant can ENABLE a global-off rule, but can NEVER disable a global-on one")
    void enabledNeverLoosens() {
        Guardrail g = rule("pii");
        // global OFF, tenant ON → stricter, allowed
        assertThat(resolver("pii", "tighten_only", t("pii", true, "monitor", Map.of()))
                .effectiveEnabled(g, false, T)).isTrue();
        // global ON, tenant OFF → tenant CANNOT disable → stays ON
        assertThat(resolver("pii", "tighten_only", t("pii", false, "monitor", Map.of()))
                .effectiveEnabled(g, true, T)).as("a tenant can't disable a global-enabled rule").isTrue();
    }

    @Test
    @DisplayName("M-NO-LOOSEN mode: a tenant can upgrade monitor→enforce, but can NEVER downgrade enforce→monitor")
    void modeNeverLoosens() {
        Guardrail g = rule("pii");
        // global monitor, tenant enforce → stricter
        assertThat(resolver("pii", "tighten_only", t("pii", true, "enforce", Map.of()))
                .effectiveMode(g, GuardrailMode.MONITOR, T)).isEqualTo(GuardrailMode.ENFORCE);
        // global enforce, tenant monitor → CANNOT downgrade → stays enforce
        assertThat(resolver("pii", "tighten_only", t("pii", true, "monitor", Map.of()))
                .effectiveMode(g, GuardrailMode.ENFORCE, T))
                .as("a tenant can't downgrade a global-enforced rule").isEqualTo(GuardrailMode.ENFORCE);
    }

    @Test
    @DisplayName("M-NO-LOOSEN caps: a tenant can LOWER a cap (stricter), never RAISE it")
    void capsNeverLoosen() {
        // global 200, tenant 50 → tighten to 50
        assertThat(resolver("max-messages", "tighten_only", t("max-messages", true, "enforce", Map.of("max", 50)))
                .effectiveIntParam("max-messages", "max", 200, T)).isEqualTo(50);
        // global 200, tenant 9000 → a raise is LOOSENING → clamped to 200
        assertThat(resolver("max-messages", "tighten_only", t("max-messages", true, "enforce", Map.of("max", 9000)))
                .effectiveIntParam("max-messages", "max", 200, T))
                .as("a tenant can't raise a cap above the global floor").isEqualTo(200);
    }

    // The set-clamp pins use a NEUTRAL rule key: the machinery is name-agnostic, and its first
    // declarer (allowed-models) retired into the identity allow-set (V29). The INTERSECTION
    // clamp, its resolver walk, and these pins outlive that consumer.

    @Test
    @DisplayName("M-NO-LOOSEN set-clamp: a tenant can NARROW (intersect), never WIDEN")
    void allowListNeverWidens() {
        // global {a,b,c}, tenant {a,b} → intersection {a,b}
        var narrow = resolver("set-clamp-probe", "tighten_only",
                t("set-clamp-probe", true, "enforce", Map.of("models", List.of("a", "b"))))
                .effectiveStringSetParam("set-clamp-probe", "models", Set.of("a", "b", "c"), T);
        assertThat(narrow).containsExactlyInAnyOrder("a", "b");
        // global {a,b}, tenant {a,b,z} → z was never globally allowed → intersection drops it
        var widen = resolver("set-clamp-probe", "tighten_only",
                t("set-clamp-probe", true, "enforce", Map.of("models", List.of("a", "b", "z"))))
                .effectiveStringSetParam("set-clamp-probe", "models", Set.of("a", "b"), T);
        assertThat(widen).as("a tenant can't add a value the operator disallowed")
                .containsExactlyInAnyOrder("a", "b");
    }

    /**
     * PORTED from {@code RulesReadThePathTest.allowedModelsReadsThePath} when the allowed-models
     * rule retired (V29): the rule was the set walk's only data-plane consumer, but the walk is
     * machinery a future set-clamped rule will use, so its pins stay - equality between the two
     * entry points for a matching credential, and THE PATH DECIDES for a row the string cannot
     * reach.
     */
    @Test
    @DisplayName("set-clamp walk: path and string agree for an org credential, and the path decides")
    void setClampResolvesThroughTheWalk() {
        var r = resolver("set-clamp-probe", "tighten_only",
                t("set-clamp-probe", true, "enforce", Map.of("models", List.of("a", "b"))));
        var orgPath = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, ORG).path();

        assertThat(r.effectiveStringSetParamAt("set-clamp-probe", "models", Set.of("a", "b", "c"), orgPath))
                .as("the walk finds the row the string lookup finds - same rows, same intersection")
                .isEqualTo(r.effectiveStringSetParam("set-clamp-probe", "models", Set.of("a", "b", "c"), T))
                .containsExactlyInAnyOrder("a", "b");

        assertThat(r.effectiveStringSetParamAt("set-clamp-probe", "models", Set.of("a", "b", "c"),
                        dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, null).path()))
                .as("a root-only path finds no row - the global set stands")
                .containsExactlyInAnyOrder("a", "b", "c");

        assertThat(r.effectiveStringSetParam("set-clamp-probe", "models", Set.of("a", "b", "c"),
                        "cred-with-no-org"))
                .as("the CONTRAST that makes the walk pin non-trivial: a string that matches "
                        + "nothing finds no row, while the path above reached it - the path decides")
                .containsExactlyInAnyOrder("a", "b", "c");
    }

    // ── the operator gate ───────────────────────────────────────────────────────

    @Test
    @DisplayName("M-LOCKED-IGNORED: policy=locked → the tenant row is inert, effective = global")
    void lockedIgnoresTenant() {
        Guardrail g = rule("pii");
        var r = resolver("pii", "locked", t("pii", true, "enforce", Map.of()));
        assertThat(r.effectiveEnabled(g, false, T)).as("locked → tenant enable ignored").isFalse();
        assertThat(r.effectiveMode(g, GuardrailMode.MONITOR, T)).isEqualTo(GuardrailMode.MONITOR);
    }

    @Test
    @DisplayName("M-RELAX-SCOPED: policy=tenant_may_relax → the clamp lifts (tenant wins, even looser)")
    void relaxLetsTenantWin() {
        Guardrail g = rule("pii");
        // global enforce, tenant monitor, relax → tenant wins (downgrade allowed by operator opt-in)
        assertThat(resolver("pii", "tenant_may_relax", t("pii", true, "monitor", Map.of()))
                .effectiveMode(g, GuardrailMode.ENFORCE, T))
                .as("operator opted this rule into tenant autonomy").isEqualTo(GuardrailMode.MONITOR);
        // a tenant can raise a cap when relaxed
        assertThat(resolver("max-messages", "tenant_may_relax", t("max-messages", true, "enforce", Map.of("max", 9000)))
                .effectiveIntParam("max-messages", "max", 200, T)).isEqualTo(9000);
    }

    @Test
    @DisplayName("M-BOOT-FALLBACK: no tenant row → pure global (P5b behavior exactly)")
    void noTenantRowIsGlobal() {
        Guardrail g = rule("pii");
        var r = resolver("pii", "tighten_only", null);
        assertThat(r.effectiveEnabled(g, true, T)).isTrue();
        assertThat(r.effectiveEnabled(g, false, T)).isFalse();
        assertThat(r.effectiveMode(g, GuardrailMode.ENFORCE, T)).isEqualTo(GuardrailMode.ENFORCE);
        assertThat(r.effectiveIntParam("max-messages", "max", 200, T)).isEqualTo(200);
        // a non-UUID scope (anon/key-scoped) also resolves to pure global
        assertThat(r.effectiveEnabled(g, false, "_anon")).isFalse();
    }
}
