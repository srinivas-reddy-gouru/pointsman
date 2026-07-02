package io.illg.gateway.routing;

import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link StaticRulesRouter} — covers pattern matching,
 * case insensitivity, default-provider fallback, null/blank model names,
 * invalid regex graceful handling, and first-match-wins order semantics.
 */
class StaticRulesRouterTest {

    // ── Standard three-provider routing setup ─────────────────────────────────

    private static final RoutingProperties STANDARD_PROPS = new RoutingProperties(
            List.of(
                    new RoutingProperties.RoutingRule("openai",    List.of("^gpt-", "^o[13]-", "^chatgpt-")),
                    new RoutingProperties.RoutingRule("anthropic", List.of("^claude-")),
                    new RoutingProperties.RoutingRule("ollama",    List.of("^llama", "^mistral", "^phi",
                                                                           "^gemma", "^qwen", "^deepseek",
                                                                           "^codellama"))
            ),
            "openai"
    );

    private final StaticRulesRouter router = TestRegistries.rulesRouter(STANDARD_PROPS);

    // ── OpenAI model families ─────────────────────────────────────────────────

    @Test
    void gptPrefixRoutesToOpenAi() {
        assertThat(router.selectProvider("gpt-4o-mini")).isEqualTo("openai");
        assertThat(router.selectProvider("gpt-4o")).isEqualTo("openai");
        assertThat(router.selectProvider("gpt-4-turbo")).isEqualTo("openai");
        assertThat(router.selectProvider("gpt-3.5-turbo")).isEqualTo("openai");
    }

    @Test
    void o1PrefixRoutesToOpenAi() {
        assertThat(router.selectProvider("o1-mini")).isEqualTo("openai");
        assertThat(router.selectProvider("o1-preview")).isEqualTo("openai");
    }

    @Test
    void o3PrefixRoutesToOpenAi() {
        assertThat(router.selectProvider("o3-mini")).isEqualTo("openai");
    }

    @Test
    void chatGptPrefixRoutesToOpenAi() {
        assertThat(router.selectProvider("chatgpt-4o-latest")).isEqualTo("openai");
    }

    // ── Anthropic model families ──────────────────────────────────────────────

    @Test
    void claudePrefixRoutesToAnthropic() {
        assertThat(router.selectProvider("claude-haiku-4-5")).isEqualTo("anthropic");
        assertThat(router.selectProvider("claude-sonnet-4-5")).isEqualTo("anthropic");
        assertThat(router.selectProvider("claude-opus-4-5")).isEqualTo("anthropic");
    }

    // ── Ollama model families ─────────────────────────────────────────────────

    @Test
    void llamaPrefixRoutesToOllama() {
        assertThat(router.selectProvider("llama3.2")).isEqualTo("ollama");
        assertThat(router.selectProvider("llama3.1:70b")).isEqualTo("ollama");
    }

    @Test
    void mistralPrefixRoutesToOllama() {
        assertThat(router.selectProvider("mistral")).isEqualTo("ollama");
        assertThat(router.selectProvider("mistral-nemo")).isEqualTo("ollama");
    }

    @Test
    void phiPrefixRoutesToOllama() {
        assertThat(router.selectProvider("phi3")).isEqualTo("ollama");
        assertThat(router.selectProvider("phi3.5")).isEqualTo("ollama");
    }

    @Test
    void gemmaPrefixRoutesToOllama() {
        assertThat(router.selectProvider("gemma2")).isEqualTo("ollama");
        assertThat(router.selectProvider("gemma2:27b")).isEqualTo("ollama");
    }

    @Test
    void qwenPrefixRoutesToOllama() {
        assertThat(router.selectProvider("qwen2.5")).isEqualTo("ollama");
        assertThat(router.selectProvider("qwen2.5-coder")).isEqualTo("ollama");
    }

    @Test
    void deepseekPrefixRoutesToOllama() {
        assertThat(router.selectProvider("deepseek-r1")).isEqualTo("ollama");
        assertThat(router.selectProvider("deepseek-coder-v2")).isEqualTo("ollama");
    }

    @Test
    void codellamaPrefixRoutesToOllama() {
        assertThat(router.selectProvider("codellama")).isEqualTo("ollama");
        assertThat(router.selectProvider("codellama:13b")).isEqualTo("ollama");
    }

    // ── Default provider fallback ─────────────────────────────────────────────

    @Test
    void unknownModelUsesDefaultProvider() {
        assertThat(router.selectProvider("unknown-model-xyz")).isEqualTo("openai");
        assertThat(router.selectProvider("gemini-pro")).isEqualTo("openai");
        assertThat(router.selectProvider("bedrock-claude")).isEqualTo("openai");
    }

    @Test
    void nullModelUsesDefaultProvider() {
        assertThat(router.selectProvider(null)).isEqualTo("openai");
    }

    @Test
    void emptyStringModelUsesDefaultProvider() {
        assertThat(router.selectProvider("")).isEqualTo("openai");
    }

    @Test
    void whitespaceOnlyModelUsesDefaultProvider() {
        assertThat(router.selectProvider("   ")).isEqualTo("openai");
    }

    // ── Case insensitivity ────────────────────────────────────────────────────

    @Test
    void routingIsCaseInsensitive() {
        assertThat(router.selectProvider("GPT-4O-MINI")).isEqualTo("openai");
        assertThat(router.selectProvider("CLAUDE-HAIKU-4-5")).isEqualTo("anthropic");
        assertThat(router.selectProvider("LLAMA3.2")).isEqualTo("ollama");
        assertThat(router.selectProvider("Mistral")).isEqualTo("ollama");
    }

    // ── First-match-wins ──────────────────────────────────────────────────────

    @Test
    void firstMatchingRuleWinsWhenMultipleRulesCouldMatch() {
        var props = new RoutingProperties(
                List.of(
                        new RoutingProperties.RoutingRule("winner",  List.of("^gpt-")),
                        new RoutingProperties.RoutingRule("loser",   List.of("^gpt-"))
                ),
                "openai"
        );
        var r = TestRegistries.rulesRouter(props);

        assertThat(r.selectProvider("gpt-4o")).isEqualTo("winner");
    }

    // ── Invalid regex is skipped gracefully ────────────────────────────────────

    @Test
    void invalidRegexPatternIsSkippedAndValidPatternsStillWork() {
        var props = new RoutingProperties(
                List.of(
                        new RoutingProperties.RoutingRule("openai", List.of("[[[invalid", "^gpt-"))
                ),
                "openai"
        );
        // Constructor must not throw
        var r = TestRegistries.rulesRouter(props);

        // Valid pattern still resolves correctly
        assertThat(r.selectProvider("gpt-4o-mini")).isEqualTo("openai");
    }

    @Test
    void allInvalidPatternsInARuleFallThroughToDefaultProvider() {
        var props = new RoutingProperties(
                List.of(
                        new RoutingProperties.RoutingRule("openai", List.of("[bad-regex"))
                ),
                "anthropic"
        );
        var r = TestRegistries.rulesRouter(props);

        assertThat(r.selectProvider("gpt-4o-mini")).isEqualTo("anthropic");
    }

    // ── Empty rules ────────────────────────────────────────────────────────────

    @Test
    void emptyRulesListAlwaysReturnsDefaultProvider() {
        var props = new RoutingProperties(List.of(), "anthropic");
        var r     = TestRegistries.rulesRouter(props);

        assertThat(r.selectProvider("gpt-4o-mini")).isEqualTo("anthropic");
        assertThat(r.selectProvider("claude-haiku-4-5")).isEqualTo("anthropic");
        assertThat(r.selectProvider("llama3.2")).isEqualTo("anthropic");
        assertThat(r.selectProvider("unknown")).isEqualTo("anthropic");
    }

    // ── Custom default provider ────────────────────────────────────────────────

    @Test
    void customDefaultProviderUsedForUnmatchedModels() {
        var props = new RoutingProperties(
                List.of(new RoutingProperties.RoutingRule("openai", List.of("^gpt-"))),
                "ollama"
        );
        var r = TestRegistries.rulesRouter(props);

        assertThat(r.selectProvider("claude-haiku-4-5")).isEqualTo("ollama");
        assertThat(r.selectProvider("llama3.2")).isEqualTo("ollama");
        assertThat(r.selectProvider("gpt-4o-mini")).isEqualTo("openai");  // still matches
    }
}
