package io.illg.gateway.routing;

import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ModelAliasResolver}.
 *
 * <p>All tests construct the resolver directly with an in-memory
 * {@link ModelAliasProperties} — no Spring context required.
 */
class ModelAliasResolverTest {

    // ── Resolver with a small alias map ───────────────────────────────────────

    private static final ModelAliasResolver RESOLVER = TestRegistries.aliasResolver(
            new ModelAliasProperties(Map.of(
                    "claude-3-haiku-20240307",    "claude-haiku-4-5",
                    "claude-3-sonnet-20240229",   "claude-sonnet-4-5",
                    "claude-3-opus-20240229",     "claude-opus-4-5",
                    "claude-haiku",               "claude-haiku-4-5",
                    "gpt-4",                      "gpt-4o"
            ))
    );

    // ── Known aliases ─────────────────────────────────────────────────────────

    @Test
    void deprecatedAnthropicHaikuIdResolvesToCanonical() {
        assertThat(RESOLVER.resolve("claude-3-haiku-20240307")).isEqualTo("claude-haiku-4-5");
    }

    @Test
    void deprecatedAnthropicSonnetIdResolvesToCanonical() {
        assertThat(RESOLVER.resolve("claude-3-sonnet-20240229")).isEqualTo("claude-sonnet-4-5");
    }

    @Test
    void deprecatedAnthropicOpusIdResolvesToCanonical() {
        assertThat(RESOLVER.resolve("claude-3-opus-20240229")).isEqualTo("claude-opus-4-5");
    }

    @Test
    void shortFormClaudeHaikuResolvesToCanonical() {
        assertThat(RESOLVER.resolve("claude-haiku")).isEqualTo("claude-haiku-4-5");
    }

    @Test
    void deprecatedGpt4ResolvesToGpt4o() {
        assertThat(RESOLVER.resolve("gpt-4")).isEqualTo("gpt-4o");
    }

    // ── No alias — pass-through ────────────────────────────────────────────────

    @Test
    void canonicalModelPassesThroughUnchanged() {
        assertThat(RESOLVER.resolve("claude-haiku-4-5")).isEqualTo("claude-haiku-4-5");
        assertThat(RESOLVER.resolve("gpt-4o-mini")).isEqualTo("gpt-4o-mini");
        assertThat(RESOLVER.resolve("llama3.2")).isEqualTo("llama3.2");
    }

    @Test
    void unknownModelPassesThroughUnchanged() {
        // typo not in alias map — pass through; intra-provider fallback handles it
        assertThat(RESOLVER.resolve("claude-haiku-4-5-6")).isEqualTo("claude-haiku-4-5-6");
        assertThat(RESOLVER.resolve("some-unknown-model")).isEqualTo("some-unknown-model");
    }

    // ── Edge cases ─────────────────────────────────────────────────────────────

    @Test
    void nullModelReturnedAsNull() {
        assertThat(RESOLVER.resolve(null)).isNull();
    }

    @Test
    void emptyStringPassesThroughUnchanged() {
        assertThat(RESOLVER.resolve("")).isEqualTo("");
    }

    @Test
    void blankStringPassesThroughUnchanged() {
        assertThat(RESOLVER.resolve("   ")).isEqualTo("   ");
    }

    // ── Case sensitivity ──────────────────────────────────────────────────────

    @Test
    void aliasLookupIsCaseSensitive() {
        // "GPT-4" (uppercase) does NOT match the alias for "gpt-4" (lowercase)
        assertThat(RESOLVER.resolve("GPT-4")).isEqualTo("GPT-4");
        assertThat(RESOLVER.resolve("CLAUDE-3-HAIKU-20240307")).isEqualTo("CLAUDE-3-HAIKU-20240307");
    }

    // ── Empty alias map ────────────────────────────────────────────────────────

    @Test
    void emptyAliasMapAlwaysPassesThrough() {
        var resolver = TestRegistries.aliasResolver(new ModelAliasProperties(Map.of()));

        assertThat(resolver.resolve("claude-3-haiku-20240307")).isEqualTo("claude-3-haiku-20240307");
        assertThat(resolver.resolve("gpt-4")).isEqualTo("gpt-4");
        assertThat(resolver.resolve("anything")).isEqualTo("anything");
    }

    @Test
    void nullAliasMapDefaultsToEmptyAndPassesThrough() {
        // ModelAliasProperties defensive copy: null → empty map
        var resolver = TestRegistries.aliasResolver(new ModelAliasProperties(null));

        assertThat(resolver.resolve("claude-haiku")).isEqualTo("claude-haiku");
    }

    // ── Chained / multi-hop (aliases are NOT chained — only one lookup) ────────

    @Test
    void aliasIsNotChainedToAnotherAlias() {
        // If alias map has: A→B and B→C, resolving A gives B (not C)
        var resolver = TestRegistries.aliasResolver(new ModelAliasProperties(Map.of(
                "model-a", "model-b",
                "model-b", "model-c"
        )));
        // resolving "model-a" gives "model-b" — one hop only, NOT "model-c"
        assertThat(resolver.resolve("model-a")).isEqualTo("model-b");
    }
}
