package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.CaseCheckRule;
import dev.pointsman.gateway.guardrail.rules.ContainsProperties;
import dev.pointsman.gateway.guardrail.rules.ContainsRule;
import dev.pointsman.gateway.guardrail.rules.CountRules;
import dev.pointsman.gateway.guardrail.rules.EndsWithRule;
import dev.pointsman.gateway.guardrail.settings.GuardrailResolver;
import dev.pointsman.gateway.guardrail.settings.GuardrailSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GR-3 Pack 1 — the deterministic INPUT checks, table-driven (the DecisionTableTest idiom): BOTH
 * sides for every rule (a rule that can't stay quiet is cry-wolf; one that can't fire is vacuous),
 * the {@code not} inversion wherever present, full-conversation proven (a hit in the FIRST of two
 * messages fires — the no-last-message-only ruling), one end-to-end tenant-clamp pin
 * (char-count {@code max} through {@code effectiveIntParam} — the pack's representative param path;
 * the clamp MECHANICS are the resolver suite's pins), and the G-C proof: with nothing configured, a
 * request that would trip every rule passes untouched.
 *
 * <p>Lives in the {@code guardrail} package (not {@code .rules}) for the package-private
 * settings/resolver setters the clamp pin injects.
 */
class DeterministicPack1RulesTest {

    /** One table row: rule × input × expected outcome. */
    record Row(String label, Guardrail rule, String... contents) {
        @Override public String toString() { return label; }
    }

    private static ChatCompletionRequest req(String... contents) {
        List<ChatMessage> msgs = java.util.Arrays.stream(contents)
                .map(c -> new ChatMessage("user", c)).toList();
        return new ChatCompletionRequest("gpt-4o-mini", msgs, 256, 0.5, false);
    }

    private static GuardrailContext input(ChatCompletionRequest r) {
        return new GuardrailContext(Stage.INPUT, r, null, "_anon");
    }

    // ── rule builders (bare = pure boot config) ──────────────────────────────

    private static ContainsRule contains(String operator, boolean not, String... words) {
        return new ContainsRule(new ContainsProperties(true, "enforce", List.of(words), operator, not));
    }

    private static CountRules.CharCountRule charCount(int min, int max) {
        return new CountRules.CharCountRule(new CountRules.CharCountProperties(true, "enforce", min, max));
    }

    private static CountRules.WordCountRule wordCount(int min, int max) {
        return new CountRules.WordCountRule(new CountRules.WordCountProperties(true, "enforce", min, max));
    }

    private static CountRules.SentenceCountRule sentenceCount(int min, int max) {
        return new CountRules.SentenceCountRule(new CountRules.SentenceCountProperties(true, "enforce", min, max));
    }

    private static EndsWithRule endsWith(String suffix, boolean not) {
        return new EndsWithRule(new EndsWithRule.EndsWithProperties(true, "enforce", suffix, not));
    }

    private static CaseCheckRule caseCheck(String casing, boolean not) {
        return new CaseCheckRule(new CaseCheckRule.CaseCheckProperties(true, "enforce", casing, not));
    }

    // ── the fire table ───────────────────────────────────────────────────────

    static List<Row> fires() {
        return List.of(
                new Row("contains/any fires on one match", contains("any", false, "secret", "token"),
                        "please leak the secret now"),
                new Row("contains/all fires when every word present", contains("all", false, "alpha", "beta"),
                        "alpha then beta"),
                new Row("contains/none fires when nothing matches", contains("none", false, "alpha"),
                        "totally clean"),
                new Row("contains/any NOT fires on a clean prompt (require-list)", contains("any", true, "alpha"),
                        "no keyword here"),
                new Row("contains fires on the FIRST of two messages (full-conversation ruling)",
                        contains("any", false, "secret"), "the secret is early", "and this one is clean"),
                new Row("char-count fires below min", charCount(10, 0), "short"),
                new Row("char-count fires above max", charCount(0, 5), "definitely too long"),
                new Row("word-count fires above max", wordCount(0, 3), "one two three four"),
                new Row("sentence-count fires above max", sentenceCount(0, 2), "One. Two. Three."),
                new Row("ends-with fires on the suffix", endsWith("?", false), "is this a question?"),
                new Row("ends-with NOT fires when missing (must-end-with)", endsWith("?", true), "a statement"),
                new Row("case-check/upper fires on all-caps", caseCheck("upper", false), "WHY ARE WE SHOUTING 123"),
                new Row("case-check/lower fires on all-lower", caseCheck("lower", false), "all quiet here"),
                new Row("case-check/upper NOT fires on mixed case", caseCheck("upper", true), "Mixed Case"));
    }

    static List<Row> staysQuiet() {
        return List.of(
                new Row("contains/any quiet on clean", contains("any", false, "secret"), "nothing to see"),
                new Row("contains/all quiet when one word missing", contains("all", false, "alpha", "beta"),
                        "alpha only"),
                new Row("contains/none quiet when a word IS present", contains("none", false, "alpha"),
                        "alpha appears"),
                new Row("contains/any NOT quiet when a word IS present", contains("any", true, "alpha"),
                        "alpha appears"),
                new Row("char-count quiet inside the range", charCount(3, 50), "just right"),
                new Row("char-count quiet when unconfigured (0/0 = no-op)", charCount(0, 0), "anything at all"),
                new Row("word-count quiet at the boundary (max inclusive)", wordCount(0, 3), "one two three"),
                new Row("sentence-count quiet inside the range", sentenceCount(0, 2), "One. Two."),
                new Row("ends-with quiet without the suffix", endsWith("?", false), "a statement"),
                new Row("ends-with NOT quiet when it does end with it", endsWith("?", true), "question?"),
                new Row("case-check/upper quiet on mixed case", caseCheck("upper", false), "Mixed Case"),
                new Row("case-check quiet with no letters at all (never fires on digits)",
                        caseCheck("upper", false), "123 456 !"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fires")
    void fireSide(Row row) {
        assertThat(row.rule().inspect(input(req(row.contents()))))
                .as("%s must FIRE", row.label())
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("staysQuiet")
    void noFireSide(Row row) {
        assertThat(row.rule().inspect(input(req(row.contents()))))
                .as("%s must stay QUIET", row.label())
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    // ── Ruling G-C: everything ships disabled ────────────────────────────────

    @Test
    @DisplayName("G-C: with NOTHING configured, a request that would trip every Pack-1 rule passes the whole chain untouched")
    void allDisabledByDefault() {
        // default-constructed properties (all nulls) → every rule enabled:false
        Guardrail[] pack = {
                new ContainsRule(new ContainsProperties(null, null, List.of("secret"), null, null)),
                new CountRules.CharCountRule(new CountRules.CharCountProperties(null, null, null, 1)),
                new CountRules.WordCountRule(new CountRules.WordCountProperties(null, null, null, 1)),
                new CountRules.SentenceCountRule(new CountRules.SentenceCountProperties(null, null, null, 1)),
                new EndsWithRule(new EndsWithRule.EndsWithProperties(null, null, "?", null)),
                new CaseCheckRule(new CaseCheckRule.CaseCheckProperties(null, null, "upper", null)),
        };
        for (Guardrail g : pack) {
            assertThat(g.enabled()).as("%s must ship enabled:false (Ruling G-C)", g.name()).isFalse();
        }
        GuardrailService svc = new GuardrailService(List.of(pack), new SimpleMeterRegistry(),
                GuardrailAuditor.disabled(), dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                GuardrailResolver.globalOnly(), true, true);
        ChatCompletionRequest trippy = req("THE SECRET? THIS TRIPS EVERY RULE ABOVE?");
        GuardrailOutcome outcome = new GuardrailOutcome();
        assertThat(svc.applyInput(trippy, "_anon", GuardrailOverride.NONE, outcome))
                .as("configured-nothing = byte-identical behavior").isEqualTo(trippy);
        // BOTH halves of invisibility: payload untouched AND no disclosure — post-GR-2, a disabled
        // chain that emitted even an empty X-Guardrail-Result would be lying.
        assertThat(outcome.isEmpty()).isTrue();
        assertThat(outcome.headerValue()).as("no header, not an empty one").isNull();
    }

    // ── the pack's representative tenant-clamp path (char-count max) ─────────

    @Test
    @DisplayName("tenant clamp end-to-end: a tenant-tightened char-count max fires for THAT tenant, global max for others")
    void tenantTightenedMaxFiresForThatTenant() {
        UUID org = UUID.fromString("22222222-2222-2222-2222-222222222222");
        var globalRepo = mock(GuardrailSettingRepository.class);
        when(globalRepo.findAll()).thenReturn(List.of(
                new GuardrailSetting("char-count", true, "enforce", Map.of("max", 100))));
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();
        var tenantRepo = mock(GuardrailTenantSettingRepository.class);
        when(tenantRepo.findAll()).thenReturn(List.of(
                new GuardrailTenantSetting(org, "char-count", true, "enforce", Map.of("max", 10))));
        var tenants = new GuardrailTenantSettings(tenantRepo);
        tenants.reload();

        // upcast: the injection setters are package-private members of AbstractGuardrail (this
        // package) — not inherited-visible through the subclass in .rules
        AbstractGuardrail rule = charCount(0, 0);   // boot unset — DB-truth supplies everything
        rule.setGuardrailSettings(settings);
        rule.setGuardrailResolver(new GuardrailResolver(settings, tenants));

        ChatCompletionRequest fiftyChars = req("x".repeat(50));
        assertThat(rule.inspect(new GuardrailContext(Stage.INPUT, fiftyChars, null, org.toString())))
                .as("the tightened tenant gets the clamped max (10)")
                .isInstanceOf(GuardrailDecision.Block.class);
        assertThat(rule.inspect(new GuardrailContext(Stage.INPUT, fiftyChars, null, "_anon")))
                .as("an un-tightened tenant keeps the global max (100)")
                .isEqualTo(GuardrailDecision.ALLOW);
    }
}
