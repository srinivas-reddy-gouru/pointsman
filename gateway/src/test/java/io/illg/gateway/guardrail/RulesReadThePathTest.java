package io.illg.gateway.guardrail;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.shadow.ScopePathShadow;
import io.illg.gateway.guardrail.rules.AllowedModelsProperties;
import io.illg.gateway.guardrail.rules.AllowedModelsRule;
import io.illg.gateway.guardrail.rules.CountRules;
import io.illg.gateway.guardrail.rules.MaxMessagesRule;
import io.illg.gateway.guardrail.rules.MaxResponseTokensRule;
import io.illg.gateway.guardrail.settings.GuardrailResolver;
import io.illg.gateway.guardrail.settings.GuardrailSettingRepository;
import io.illg.gateway.guardrail.settings.GuardrailSettings;
import io.illg.gateway.guardrail.settings.GuardrailTenantSetting;
import io.illg.gateway.guardrail.settings.GuardrailTenantSettingRepository;
import io.illg.gateway.guardrail.settings.GuardrailTenantSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The rules read the path. Each of the four per-scope-param rules - the count family,
 * allowed-models, max-messages, max-response-tokens - and the service's effEnabled/effMode resolve
 * ALONG the context's scope path when one is present, and by the tenant string when it is null.
 *
 * <p>Two properties, pinned separately per family:
 *
 * <p><b>Equality.</b> For an organisation-backed credential the two mechanisms give IDENTICAL
 * results (the path's tenant node carries the scope derived from the organisation, so the walk
 * finds the same row the string lookup finds); for a credential with no organisation both find
 * nothing and the global value stands. Nothing yet supplies a path on real traffic, so this is
 * also the no-behaviour-change claim.
 *
 * <p><b>The path decides.</b> A pin per family where the string matches nothing but the path
 * reaches the org's row, asserting the row APPLIES. The string/path pair is deliberately
 * mismatched - a real caller derives both from one credential - because it is the only observable
 * difference between "reads the path" and "still reads the string", and it is what the per-family
 * mutation (use the string even when a path is present) reddens.
 */
class RulesReadThePathTest {

    private static final UUID ORG = UUID.fromString("33333333-3333-3333-3333-333333333333");
    /** A credential the STRING lookup can do nothing with (non-UUID → no org row ever matches). */
    private static final String NO_MATCH = "cred-with-no-org";

    private static final ScopePath ORG_PATH = ScopePathShadow.derive(null, ORG).path();
    private static final ScopePath ROOT_PATH = ScopePathShadow.derive(null, null).path();

    /** One resolver, all six tenant rows at ORG - rules are keyed by name, so they don't interfere. */
    private static GuardrailResolver resolver() {
        var globalRepo = mock(GuardrailSettingRepository.class);
        when(globalRepo.findAll()).thenReturn(List.of());
        var settings = new GuardrailSettings(globalRepo);
        settings.reload();

        var tenantRepo = mock(GuardrailTenantSettingRepository.class);
        // V28: the constructor sets the row's scope, so a mocked repo's rows are walkable as-is
        when(tenantRepo.findAll()).thenReturn(List.of(
                new GuardrailTenantSetting(ORG, "char-count", true, "enforce", Map.of("max", 20)),
                new GuardrailTenantSetting(ORG, "allowed-models", true, "enforce",
                        Map.of("models", List.of("gpt-4o"))),
                new GuardrailTenantSetting(ORG, "max-messages", true, "enforce", Map.of("max", 1)),
                new GuardrailTenantSetting(ORG, "max-response-tokens", true, "enforce", Map.of("max", 1)),
                new GuardrailTenantSetting(ORG, "flip-target", true, "monitor", Map.of()),
                new GuardrailTenantSetting(ORG, "escalate-target", true, "enforce", Map.of())));
        var tenant = new GuardrailTenantSettings(tenantRepo);
        tenant.reload();
        return new GuardrailResolver(settings, tenant);
    }

    private static ChatCompletionRequest req(int messages, String content, String model) {
        List<ChatMessage> ms = new ArrayList<>();
        for (int i = 0; i < messages; i++) {
            ms.add(new ChatMessage("user", content));
        }
        return new ChatCompletionRequest(model, ms, 256, null, false);
    }

    private static GuardrailContext in(ChatCompletionRequest request, String tenantId, ScopePath path) {
        return new GuardrailContext(Stage.INPUT, request, null, tenantId, path);
    }

    private static GuardrailContext out(ChatCompletionResponse response, String tenantId, ScopePath path) {
        return new GuardrailContext(Stage.OUTPUT, req(1, "hi", "gpt-4o"), response, tenantId, path);
    }

    /** usage.total_tokens = 2, over the tenant ceiling of 1. */
    private static ChatCompletionResponse resp() {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")),
                new Usage(1, 1, 2));
    }

    // ── the four rule families: path and null identical; the path decides when present ──────────

    /** Shared shape of the four per-rule pins: same probe through (org string, path), (org string,
     *  null), (no-org string, root path), (no-org string, null) - identical pairwise; the org pair
     *  is a Block so the equality is non-trivial; and the path ALONE reaches the row. */
    private void pinFamily(AbstractGuardrail rule, GuardrailContextFactory ctx) {
        rule.setGuardrailResolver(resolver());

        GuardrailDecision viaPath = rule.inspect(ctx.at(ORG.toString(), ORG_PATH));
        GuardrailDecision viaString = rule.inspect(ctx.at(ORG.toString(), null));
        assertThat(viaPath)
                .as("org credential: the walk finds the row the string lookup finds")
                .isEqualTo(viaString)
                .as("non-trivially: the tenant tightening applies through BOTH")
                .isInstanceOf(GuardrailDecision.Block.class);

        GuardrailDecision rootViaPath = rule.inspect(ctx.at(NO_MATCH, ROOT_PATH));
        GuardrailDecision rootViaString = rule.inspect(ctx.at(NO_MATCH, null));
        assertThat(rootViaPath)
                .as("no-org credential: a root-only path finds no override, like a failed string lookup")
                .isEqualTo(rootViaString)
                .isInstanceOf(GuardrailDecision.Allow.class);

        assertThat(rule.inspect(ctx.at(NO_MATCH, ORG_PATH)))
                .as("the path DECIDES when present: a row the string cannot reach still applies - "
                        + "this is the pin the use-the-string-anyway mutation reddens")
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    private interface GuardrailContextFactory {
        GuardrailContext at(String tenantId, ScopePath path);
    }

    @Test
    @DisplayName("count family: the tenant ceiling resolves along the path when one is present")
    void countFamilyReadsThePath() {
        pinFamily(new CountRules.CharCountRule(
                        new CountRules.CharCountProperties(true, "enforce", 0, 0)),
                (tenantId, path) -> in(req(1, "x".repeat(50), "gpt-4o"), tenantId, path));
    }

    @Test
    @DisplayName("allowed-models: the tenant allow-list resolves along the path when one is present")
    void allowedModelsReadsThePath() {
        pinFamily(new AllowedModelsRule(new AllowedModelsProperties(true, "enforce", List.of())),
                (tenantId, path) -> in(req(1, "hi", "gpt-4o-mini"), tenantId, path));
    }

    @Test
    @DisplayName("max-messages: the tenant ceiling resolves along the path when one is present")
    void maxMessagesReadsThePath() {
        pinFamily(new MaxMessagesRule(true, "enforce", 200),
                (tenantId, path) -> in(req(2, "hi", "gpt-4o"), tenantId, path));
    }

    @Test
    @DisplayName("max-response-tokens: the tenant ceiling resolves along the path when one is present")
    void maxResponseTokensReadsThePath() {
        pinFamily(new MaxResponseTokensRule(true, "enforce", 32_768),
                (tenantId, path) -> out(resp(), tenantId, path));
    }

    // ── effEnabled / effMode in the service ─────────────────────────────────────────────────────

    /** Boot-disabled; the ORG row flips it on. Whether it RUNS is the observable effEnabled. */
    private static final class FlipTarget implements Guardrail {
        final List<GuardrailContext> seen = new ArrayList<>();
        @Override public String name() { return "flip-target"; }
        @Override public boolean enabled() { return false; }
        @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
        @Override public GuardrailDecision inspect(GuardrailContext ctx) {
            seen.add(ctx);
            return GuardrailDecision.ALLOW;
        }
    }

    /** Boot-MONITOR and always blocking; the ORG row escalates to enforce. Whether the block
     *  THROWS (enforce) or only flags (monitor) is the observable effMode. */
    private static final class EscalateTarget implements Guardrail {
        @Override public String name() { return "escalate-target"; }
        @Override public GuardrailMode mode() { return GuardrailMode.MONITOR; }
        @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
        @Override public GuardrailDecision inspect(GuardrailContext ctx) {
            return new GuardrailDecision.Block("guardrail_violation", "always");
        }
    }

    private static GuardrailService service(Guardrail g) {
        return new GuardrailService(List.of(g), new SimpleMeterRegistry(), GuardrailAuditor.disabled(),
                io.illg.gateway.observability.GatewayTracing.disabled(), resolver(), true, false);
    }

    @Test
    @DisplayName("effEnabled: identical through path and string for both credentials, and the path decides")
    void effEnabledReadsThePath() {
        var probe = req(1, "hi", "gpt-4o");

        FlipTarget viaPath = new FlipTarget();
        service(viaPath).applyInput(probe, ORG.toString(), ORG_PATH, GuardrailOverride.NONE, new GuardrailOutcome());
        FlipTarget viaString = new FlipTarget();
        service(viaString).applyInput(probe, ORG.toString(), GuardrailOverride.NONE, new GuardrailOutcome());
        assertThat(viaPath.seen).as("org credential: enabled resolves identically - the row flips it ON")
                .hasSameSizeAs(viaString.seen).hasSize(1);

        FlipTarget rootViaPath = new FlipTarget();
        service(rootViaPath).applyInput(probe, NO_MATCH, ROOT_PATH, GuardrailOverride.NONE, new GuardrailOutcome());
        FlipTarget rootViaString = new FlipTarget();
        service(rootViaString).applyInput(probe, NO_MATCH, GuardrailOverride.NONE, new GuardrailOutcome());
        assertThat(rootViaPath.seen).as("no-org credential: boot-disabled stays off through both")
                .hasSameSizeAs(rootViaString.seen).isEmpty();

        FlipTarget pathDecides = new FlipTarget();
        service(pathDecides).applyInput(probe, NO_MATCH, ORG_PATH, GuardrailOverride.NONE, new GuardrailOutcome());
        assertThat(pathDecides.seen)
                .as("the path DECIDES when present: the enabling row is reachable only through the walk")
                .hasSize(1);
    }

    @Test
    @DisplayName("effMode: identical through path and string for both credentials, and the path decides")
    void effModeReadsThePath() {
        var probe = req(1, "hi", "gpt-4o");

        assertThatThrownBy(() -> service(new EscalateTarget())
                .applyInput(probe, ORG.toString(), ORG_PATH, GuardrailOverride.NONE, new GuardrailOutcome()))
                .as("org credential via path: the row escalates monitor to enforce - the block throws")
                .isInstanceOf(GuardrailViolationException.class);
        assertThatThrownBy(() -> service(new EscalateTarget())
                .applyInput(probe, ORG.toString(), GuardrailOverride.NONE, new GuardrailOutcome()))
                .as("org credential via string: identical")
                .isInstanceOf(GuardrailViolationException.class);

        var rootOutcomeViaPath = new GuardrailOutcome();
        assertThatCode(() -> service(new EscalateTarget())
                .applyInput(probe, NO_MATCH, ROOT_PATH, GuardrailOverride.NONE, rootOutcomeViaPath))
                .as("no-org credential via root path: boot MONITOR stands - flag, no throw")
                .doesNotThrowAnyException();
        var rootOutcomeViaString = new GuardrailOutcome();
        assertThatCode(() -> service(new EscalateTarget())
                .applyInput(probe, NO_MATCH, GuardrailOverride.NONE, rootOutcomeViaString))
                .as("no-org credential via string: identical")
                .doesNotThrowAnyException();
        assertThat(rootOutcomeViaPath.headerValue())
                .as("identical down to the flag the monitor path records")
                .isEqualTo(rootOutcomeViaString.headerValue());

        assertThatThrownBy(() -> service(new EscalateTarget())
                .applyInput(probe, NO_MATCH, ORG_PATH, GuardrailOverride.NONE, new GuardrailOutcome()))
                .as("the path DECIDES when present: the escalating row is reachable only through the walk")
                .isInstanceOf(GuardrailViolationException.class);
    }
}
