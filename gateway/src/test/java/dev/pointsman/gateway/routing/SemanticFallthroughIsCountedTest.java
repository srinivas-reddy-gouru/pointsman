package dev.pointsman.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.config.RoutingProperties;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * M-DEGRADED-IS-COUNTED for the semantic router: every way a blank-model request falls through
 * to the mode tiers has a name and a count on the scrape. Until 2026-09-03 the fallthroughs were
 * log.debug lines, so a group whose description quietly stopped matching looked identical to a
 * group that never matched. Lives here because the description embedding runs in the
 * package-private {@code init()} hook.
 */
class SemanticFallthroughIsCountedTest {

    private final PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    @Test
    @DisplayName("a below-threshold prompt is counted as such, on the scrape")
    void theBelowThresholdFallthroughIsCounted() {
        RoutingProperties routing = new RoutingProperties(List.of(), "openai",
                Map.of("db", new RoutingProperties.ModelGroup("priority",
                        List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)),
                        null, null, "questions about relational databases and SQL")),
                null, null, null, false, Map.of());
        SemanticGroupRouter router = new SemanticGroupRouter(
                new CandidateResolver(routing, new WhenExpressionEvaluator()),
                new HashingTextEmbedder(), 0.999, prom);
        router.init();

        Optional<SemanticGroupRouter.SemanticMatch> match =
                router.resolveGroup(List.of(new ChatMessage("user", "write me a haiku about rain")));

        assertThat(match).as("an unrelated prompt against a 0.999 floor falls through").isEmpty();
        assertThat(prom.get("pointsman.routing.semantic").tag("outcome", "below_threshold").counter().count())
                .isEqualTo(1.0);
        assertThat(prom.scrape()).contains("pointsman_routing_semantic_total{outcome=\"below_threshold\"}");
    }

    @Test
    @DisplayName("an unconfigured router counts every request as unconfigured, never as a silent miss")
    void theUnconfiguredCaseIsCountedToo() {
        SemanticGroupRouter router = new SemanticGroupRouter(
                new CandidateResolver(new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of()),
                        new WhenExpressionEvaluator()),
                new HashingTextEmbedder(), 0.75, prom);
        router.init();

        assertThat(router.resolveGroup(List.of(new ChatMessage("user", "anything")))).isEmpty();
        assertThat(prom.get("pointsman.routing.semantic").tag("outcome", "unconfigured").counter().count())
                .isEqualTo(1.0);
    }
}
