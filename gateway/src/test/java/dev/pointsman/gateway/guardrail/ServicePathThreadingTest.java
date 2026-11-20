package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The service threading a scope path to BOTH context construction sites: a path-taking entry point
 * puts the caller's path on the context, a string-taking one leaves it null, and (with no tenant
 * rows in play - the resolver here is global-only) the guardrail results are identical either way.
 * How the rules and effEnabled/effMode RESOLVE through a path is {@link RulesReadThePathTest}.
 *
 * <p>The two sites are SEPARATE (the input chain and the output chain), which is why both are
 * pinned: a single-site pin would not notice the output chain dropping the path.
 */
class ServicePathThreadingTest {

    /** Captures every context it is shown, and allows unchanged. */
    private static final class Capturing implements Guardrail {
        final List<GuardrailContext> seen = new ArrayList<>();

        @Override public String name() { return "capturing"; }
        @Override public Set<Stage> stages() { return Set.of(Stage.INPUT, Stage.OUTPUT); }
        @Override public GuardrailDecision inspect(GuardrailContext ctx) {
            seen.add(ctx);
            return GuardrailDecision.ALLOW;
        }
    }

    private static final ScopePath PATH = new ScopePath(List.of(
            new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT),
            new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.PLATFORM)));

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "hello")), 256, null, false);
    }

    private static ChatCompletionResponse response() {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "hi"), "stop")),
                new dev.pointsman.gateway.api.dto.Usage(1, 1, 2));
    }

    private static GuardrailService serviceWith(Capturing g) {
        return new GuardrailService(List.of(g), new SimpleMeterRegistry(), GuardrailAuditor.disabled(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                dev.pointsman.gateway.guardrail.settings.GuardrailResolver.globalOnly(), true, false);
    }

    @Test
    @DisplayName("the path-taking entry points put the caller's path on the context, at BOTH sites")
    void bothSitesCarryThePath() {
        Capturing g = new Capturing();
        GuardrailService svc = serviceWith(g);

        var req = request();
        svc.applyInput(req, "org-1", PATH, GuardrailOverride.NONE, new GuardrailOutcome());
        svc.applyOutput(response(), req, "org-1", PATH, GuardrailOverride.NONE, new GuardrailOutcome());

        assertThat(g.seen).hasSize(2);
        assertThat(g.seen.get(0).stage()).isEqualTo(Stage.INPUT);
        assertThat(g.seen.get(0).scopePath()).as("input chain").isSameAs(PATH);
        assertThat(g.seen.get(1).stage()).isEqualTo(Stage.OUTPUT);
        assertThat(g.seen.get(1).scopePath()).as("output chain - a separate site").isSameAs(PATH);
        assertThat(g.seen).allSatisfy(c ->
                assertThat(c.tenantId()).as("the string rides alongside").isEqualTo("org-1"));
    }

    @Test
    @DisplayName("the string-taking entry points leave the path null, and results are identical")
    void stringEntryPointsLeaveItNull() {
        Capturing withPath = new Capturing();
        Capturing withoutPath = new Capturing();

        var req = request();
        var a = serviceWith(withPath).applyInput(req, "org-1", PATH, GuardrailOverride.NONE, new GuardrailOutcome());
        var b = serviceWith(withoutPath).applyInput(req, "org-1", GuardrailOverride.NONE, new GuardrailOutcome());

        assertThat(withoutPath.seen.get(0).scopePath())
                .as("null means resolve the way this request always has").isNull();
        assertThat(a).as("results identical through both entry points").isEqualTo(b);
    }
}
