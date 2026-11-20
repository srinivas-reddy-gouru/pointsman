package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link RouteFilterChain} — the plug-and-play registry's ordering and config-disable. */
class RouteFilterChainTest {

    private static final RouteContext CTX = new RouteContext(null, "g");

    private static RouteFilter filter(String name, int order, UnaryOperator<List<RouteCandidate>> op) {
        return new RouteFilter() {
            public String name() { return name; }
            public int order() { return order; }
            public List<RouteCandidate> apply(List<RouteCandidate> c, RouteContext ctx) { return op.apply(c); }
        };
    }

    @Test
    void runsFiltersSortedByOrderNotRegistrationOrder() {
        RouteFilterChain chain = new RouteFilterChain(List.of(
                filter("a", 30, UnaryOperator.identity()),
                filter("b", 10, UnaryOperator.identity()),
                filter("c", 20, UnaryOperator.identity())), "");
        assertThat(chain.activeFilters()).containsExactly("b", "c", "a");
    }

    @Test
    void disabledFiltersAreSkipped() {
        RouteFilterChain chain = new RouteFilterChain(List.of(
                filter("a", 10, UnaryOperator.identity()),
                filter("b", 20, UnaryOperator.identity()),
                filter("c", 30, UnaryOperator.identity())), " a , c ");   // whitespace tolerated
        assertThat(chain.activeFilters()).containsExactly("b");
    }

    @Test
    void appliesEachFilterInTurnNarrowingTheSet() {
        RouteCandidate gpt = RouteCandidate.of("openai", "gpt-4o-mini");
        RouteCandidate llama = RouteCandidate.of("ollama", "llama3.3");
        RouteFilterChain chain = new RouteFilterChain(List.of(
                filter("drop-llama", 10, c -> c.stream().filter(x -> !x.model().equals("llama3.3")).toList())), "");

        assertThat(chain.apply(List.of(gpt, llama), CTX)).containsExactly(gpt);
    }

    @Test
    void emptyChainIsAPassThrough() {
        RouteCandidate gpt = RouteCandidate.of("openai", "gpt-4o-mini");
        assertThat(new RouteFilterChain(List.of(), "").apply(List.of(gpt), CTX)).containsExactly(gpt);
    }
}
