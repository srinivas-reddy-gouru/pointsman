package dev.pointsman.gateway.routing.strategy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Round-robin keeps one counter per GROUP, not one per bean.
 *
 * <p>The strategy is a singleton, so a single shared counter was shared by every group configured
 * to use it, and two groups drawing from one sequence interleave: with A and B both rotating over
 * two candidates, arrivals A B A B advance the counter 0 1 2 3, so A gets 0 and 2 - both candidate
 * zero - while B gets 1 and 3. Each group's rotation is decided by the other group's traffic.
 */
class RoundRobinPerGroupTest {

    private final RoundRobinStrategy strategy = new RoundRobinStrategy();

    private static final List<RouteCandidate> TWO = List.of(
            RouteCandidate.of("openai", "gpt-4o-mini"),
            RouteCandidate.of("anthropic", "claude-haiku-4-5"));

    /**
     * M-A-NEW-GROUP-STARTS-AT-THE-TOP-OF-ITS-ROTATION. The sharpest discriminator, and it needs an
     * ODD number of prior requests to be one: after a single request to group A, group B's first
     * request must still get candidate ZERO. Under one shared counter it gets candidate one -
     * group B's rotation begins wherever group A's traffic happened to leave the counter.
     *
     * <p>Written this way deliberately. The obvious test - run A twice, then B twice, and check
     * both rotated - passes under BOTH implementations, because an even number of prior requests
     * leaves the shared counter back in phase. A test that cannot fail against the defect is worse
     * than no test, since its name claims coverage it does not have.
     */
    @Test
    void M_A_NEW_GROUP_STARTS_AT_THE_TOP_OF_ITS_ROTATION() {
        assertThat(pick("group-a")).isEqualTo("openai:gpt-4o-mini");

        assertThat(pick("group-b")).isEqualTo("openai:gpt-4o-mini");
    }

    /**
     * M-INTERLEAVED-ARRIVALS-DO-NOT-STARVE-A-CANDIDATE. The same property under the real arrival
     * order rather than group-at-a-time: A B A B, which under one shared counter gave group A only
     * candidate zero and group B only candidate one.
     */
    @Test
    void M_INTERLEAVED_ARRIVALS_DO_NOT_STARVE_A_CANDIDATE() {
        String a1 = pick("group-a");
        String b1 = pick("group-b");
        String a2 = pick("group-a");
        String b2 = pick("group-b");

        assertThat(a1).isNotEqualTo(a2);
        assertThat(b1).isNotEqualTo(b2);
    }

    /**
     * M-ROTATION-IS-REPRODUCIBLE-FROM-A-FRESH-INSTANCE. Every group starts at index 0, so the same
     * request sequence produces the same assignment. Under the shared counter a group's starting
     * phase depended on how much unrelated traffic had passed since boot, which is why the old
     * behaviour was not reproducible across restarts.
     */
    @Test
    void M_ROTATION_IS_REPRODUCIBLE_FROM_A_FRESH_INSTANCE() {
        List<String> first = List.of(pick("g"), pick("g"), pick("g"));

        RoundRobinStrategy restarted = new RoundRobinStrategy();
        List<String> second = List.of(
                pick(restarted, "g"), pick(restarted, "g"), pick(restarted, "g"));

        assertThat(second).isEqualTo(first);
    }

    /**
     * M-A-SHRUNK-CANDIDATE-SET-STILL-ROTATES. The filter chain runs before selection, so the same
     * group can present three candidates on one request and one on the next. floorMod keeps the
     * index valid; this pins that the strategy never throws on a narrowed set.
     */
    @Test
    void M_A_SHRUNK_CANDIDATE_SET_STILL_ROTATES() {
        pick("g");
        pick("g");
        RouteCandidate only = RouteCandidate.of("openai", "gpt-4o-mini");

        assertThat(strategy.select(context("g"), List.of(only)).candidate()).isEqualTo(only);
    }

    /**
     * M-A-CONTEXT-WITH-NO-GROUP-DOES-NOT-THROW. A hand-built fixture context can carry a null
     * group. Routing must never break a request, so those bucket together rather than failing.
     */
    @Test
    void M_A_CONTEXT_WITH_NO_GROUP_DOES_NOT_THROW() {
        RoutingContext noGroup = new RoutingContext(null, "_anon", java.util.Map.of(), null, null, null);

        assertThat(strategy.select(noGroup, TWO).candidate()).isNotNull();
        assertThat(strategy.select(noGroup, TWO).candidate()).isNotNull();
    }

    private String pick(String group) {
        return pick(strategy, group);
    }

    private static String pick(RoundRobinStrategy s, String group) {
        return s.select(context(group), TWO).candidate().id();
    }

    private static RoutingContext context(String group) {
        return RoutingContext.of("chat-smart", "_anon", null, null, group);
    }
}
