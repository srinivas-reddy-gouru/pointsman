package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.RouteDirectives;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * X-Route-Mode: consistency binds BEFORE the attempt (the pre-attempt half of REQ-S9-03).
 * Measured live: a 600-request run to a concrete model produced 537 health-filter skips where the
 * pinned model was never attempted and the fallback tail served - and consistency mode would not
 * have prevented one of them, because the filter contract carried no directives. A header that
 * mostly keeps its promise is the defect class this project removes.
 *
 * <p>The ruling: under consistency, advisory health state (cooldown, breaker) never substitutes a
 * different model for the pinned one - the pinned model's candidates survive the health filter and
 * the ATTEMPT is the probe. Refusal, when it comes, is typed and based on the real outcome (the
 * breaker's local rejection or the provider's own error through the ladder's consistency
 * exhaustion), never on gateway-held advisory state that the wedged-breaker finding proved can be
 * stale for nine hours. Non-pinned candidates are still health-filtered; availability mode is
 * untouched.
 */
class HealthFilterConsistencyTest {

    private static final RouteCandidate KIMI = RouteCandidate.of("kimi", "kimi-k2.6");
    private static final RouteCandidate TAIL = RouteCandidate.of("openai", "gpt-4o-mini");

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final HealthFilter filter = new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown));

    private static RouteContext context(String pinnedModel, RouteDirectives directives) {
        ChatCompletionRequest request = new ChatCompletionRequest(pinnedModel,
                List.of(new ChatMessage("user", "hello")), null, null, false);
        PipelineContext pipeline = new PipelineContext(null, null, null,
                new ResolutionOutcome.Target(pinnedModel, ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure(pinnedModel, pinnedModel,
                                List.of(ResolutionOutcome.Reason.EXACT))));
        return new RouteContext(request, pinnedModel, pipeline, directives);
    }

    private static RouteDirectives consistency() {
        return new RouteDirectives(RouteDirectives.Mode.CONSISTENCY,
                RouteDirectives.Preference.BALANCED, null);
    }

    @Test
    @DisplayName("consistency: a cooled-down pinned model survives the filter - the attempt is the probe")
    void consistencyRetainsTheCooledPinnedModel() {
        cooldown.cooldown(KIMI.id());

        List<RouteCandidate> out = filter.apply(List.of(KIMI, TAIL), context("kimi-k2.6", consistency()));

        assertThat(out).as("the 537-skip defect: the pinned model must not be silently replaced "
                + "by the tail while the caller's header promises same-model-only")
                .contains(KIMI);
    }

    @Test
    @DisplayName("consistency: an open-breaker pinned model survives - its local rejection is the honest refusal")
    void consistencyRetainsTheOpenBreakerPinnedModel() {
        breakers.circuitBreaker("kimi").transitionToOpenState();

        List<RouteCandidate> out = filter.apply(List.of(KIMI, TAIL), context("kimi-k2.6", consistency()));

        assertThat(out).contains(KIMI);
    }

    @Test
    @DisplayName("availability (the default): a cooled pinned model is still dropped - unchanged behavior")
    void availabilityStillDropsTheCooledModel() {
        cooldown.cooldown(KIMI.id());

        List<RouteCandidate> out = filter.apply(List.of(KIMI, TAIL),
                context("kimi-k2.6", RouteDirectives.DEFAULTS));

        assertThat(out).containsExactly(TAIL);
    }

    @Test
    @DisplayName("no directives at all (legacy callers): unchanged behavior")
    void nullDirectivesBehaveAsAvailability() {
        cooldown.cooldown(KIMI.id());

        List<RouteCandidate> out = filter.apply(List.of(KIMI, TAIL), context("kimi-k2.6", null));

        assertThat(out).containsExactly(TAIL);
    }

    @Test
    @DisplayName("consistency exempts ONLY the pinned model: a cooled non-pinned sibling is still dropped")
    void consistencyDoesNotExemptNonPinnedCandidates() {
        cooldown.cooldown(TAIL.id());

        List<RouteCandidate> out = filter.apply(List.of(KIMI, TAIL), context("kimi-k2.6", consistency()));

        assertThat(out).containsExactly(KIMI);
    }
}
