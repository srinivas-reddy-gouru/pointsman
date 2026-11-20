package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link QuotaFilter} — over-quota providers are excluded before the strategy fires.
 */
class QuotaFilterTest {

    private static final RouteCandidate OPENAI    = RouteCandidate.of("openai",    "gpt-4o-mini", 1);
    private static final RouteCandidate ANTHROPIC = RouteCandidate.of("anthropic", "claude-haiku", 1);
    private static final RouteCandidate OLLAMA    = RouteCandidate.of("ollama",    "llama3.2",    1);

    private static ProviderHealthRegistry registryWithLimit(long tpm) {
        return new ProviderHealthRegistry(new RoutingProperties(
                List.of(), "openai", Map.of(), null, null, null, false,
                Map.of("openai", new RoutingProperties.ProviderRateLimit(tpm, 0))));
    }

    private static RouteContext ctx(String text) {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "chat", List.of(new ChatMessage("user", text)), null, null, false);
        return new RouteContext(req, "chat");
    }

    // ── Candidates within quota pass unchanged ────────────────────────────────

    @Test
    void passesAllCandidatesWhenNoneOverQuota() {
        ProviderHealthRegistry reg = registryWithLimit(10_000);
        reg.recordOutbound("openai", 1_000, 0);   // 10% — well within limit

        QuotaFilter filter = new QuotaFilter(reg);
        List<RouteCandidate> result = filter.apply(List.of(OPENAI, ANTHROPIC), ctx("hello"));

        assertThat(result).containsExactly(OPENAI, ANTHROPIC);
    }

    // ── Over-quota provider is excluded ──────────────────────────────────────

    @Test
    void dropsOverQuotaProvider() {
        ProviderHealthRegistry reg = registryWithLimit(10_000);
        reg.recordOutbound("openai", 9_500, 0);   // 95% — above 90% threshold

        QuotaFilter filter = new QuotaFilter(reg);
        List<RouteCandidate> result = filter.apply(List.of(OPENAI, ANTHROPIC), ctx("hello"));

        // OpenAI is over quota; Anthropic has no limit configured → always available.
        assertThat(result).containsExactly(ANTHROPIC);
        assertThat(result).doesNotContain(OPENAI);
    }

    // ── Fail-open when every candidate is over quota ─────────────────────────

    @Test
    void failsOpenWhenAllCandidatesOverQuota() {
        // Two providers each at 95% of their configured limits.
        ProviderHealthRegistry reg = new ProviderHealthRegistry(new RoutingProperties(
                List.of(), "openai", Map.of(), null, null, null, false,
                Map.of("openai",    new RoutingProperties.ProviderRateLimit(10_000, 0),
                       "anthropic", new RoutingProperties.ProviderRateLimit(5_000,  0))));
        reg.recordOutbound("openai",    9_500, 0);
        reg.recordOutbound("anthropic", 4_800, 0);

        QuotaFilter filter = new QuotaFilter(reg);
        List<RouteCandidate> result = filter.apply(List.of(OPENAI, ANTHROPIC), ctx("hello"));

        // Fail-open: return full list rather than an empty set.
        assertThat(result).containsExactly(OPENAI, ANTHROPIC);
    }

    // ── Providers without a configured limit are never filtered ──────────────

    @Test
    void providerWithNoConfiguredLimitIsAlwaysAvailable() {
        // Ollama has no provider-limit entry → isAvailable always returns true.
        ProviderHealthRegistry reg = registryWithLimit(10_000);
        reg.recordOutbound("openai", 9_500, 0);   // openai over quota

        QuotaFilter filter = new QuotaFilter(reg);
        List<RouteCandidate> result = filter.apply(List.of(OPENAI, OLLAMA), ctx("hello"));

        assertThat(result).containsExactly(OLLAMA);
    }

    // ── Null request body is handled gracefully ───────────────────────────────

    @Test
    void nullRequestBodyDefaultsToMinimumTokenEstimate() {
        ProviderHealthRegistry reg = registryWithLimit(10_000);
        // Register nothing — openai has plenty of headroom even for the minimum token estimate.

        QuotaFilter filter = new QuotaFilter(reg);
        RouteContext nullCtx = new RouteContext(null, "chat");
        List<RouteCandidate> result = filter.apply(List.of(OPENAI), nullCtx);

        assertThat(result).containsExactly(OPENAI);
    }

    // ── Filter metadata ───────────────────────────────────────────────────────

    @Test
    void nameIsQuota() {
        assertThat(new QuotaFilter(registryWithLimit(0)).name()).isEqualTo("quota");
    }

    @Test
    void orderIsBetweenBudgetAndHealth() {
        // HealthFilter = 30. QuotaFilter must run before it (order 20–30 band).
        int order = new QuotaFilter(registryWithLimit(0)).order();
        assertThat(order).isGreaterThan(20).isLessThan(30);
    }
}
