package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * RT-3 (REQ-S7-04) — a served arm's reward cost-baseline is the candidate set of the rung that ACTUALLY
 * served, not the stale original set. {@link FallbackLadder.LadderState#servingRungCandidateIds} drops the
 * deployments already attempted-and-failed before the serving arm, so a fallback serve is judged against
 * what was genuinely on the table at its selection — a cheaper sibling that already failed no longer drags
 * the baseline. The primary serve (nothing failed yet) keeps the full set, so no existing reward regresses.
 */
class ServingRungBaselineTest {

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");    // cheap, primary
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RouteCandidate C = RouteCandidate.of("ollama", "llama3.2");

    private FallbackLadder.LadderState started() {
        FallbackLadder ladder = TestLadders.ladder(mock(CandidateResolver.class));
        ResolvedGroup group = new ResolvedGroup("chat-smart", List.of(A, B, C), "priority", null, null);
        return ladder.start(A, group, null, null);   // primary A is the only attempted deployment so far
    }

    @Test
    void primaryServeKeepsTheFullCandidateSet() {
        // A (the primary) serves → nothing failed → baseline is the whole group (unchanged behavior).
        assertThat(started().servingRungCandidateIds(A.id()))
                .containsExactly(A.id(), B.id(), C.id());
    }

    @Test
    void fallbackServeDropsTheAlreadyFailedSibling() {
        // B serves after A (the primary) failed → the baseline is {B, C}: A is off the table (it failed),
        // B is the serving arm, C was still untried. Mutation: return the full group → A leaks back → red.
        assertThat(started().servingRungCandidateIds(B.id()))
                .containsExactly(B.id(), C.id())
                .doesNotContain(A.id());
    }
}
