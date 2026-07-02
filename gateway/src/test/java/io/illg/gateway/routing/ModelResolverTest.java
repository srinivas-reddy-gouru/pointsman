package io.illg.gateway.routing;

import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.config.RoutingProperties.Candidate;
import io.illg.gateway.config.RoutingProperties.ModelGroup;
import io.illg.gateway.config.RoutingProperties.RoutingRule;
import io.illg.gateway.routing.ModelResolver.Reason;
import io.illg.gateway.routing.ModelResolver.Resolution;
import io.illg.gateway.tenancy.PricingProperties;
import io.illg.gateway.tenancy.PricingProperties.ModelRate;
import org.junit.jupiter.api.Nested;
import io.illg.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Exhaustive tests for {@link ModelResolver} — the ingestion front door. Every request's model string
 * passes through here first, so it must handle the full space: known / group / alias / versioned /
 * unknown / absent / malformed input, the {@code default-tier} on/off, provider-family inference, and
 * never throw. Organised by resolution path.
 */
class ModelResolverTest {

    // ── Fixtures: a realistic catalog (groups + pricing + aliases) and the routing rules ───────────

    private static final RoutingProperties ROUTING = new RoutingProperties(
            List.of(
                    new RoutingRule("openai",    List.of("^gpt-", "^o[13]-", "^chatgpt-")),
                    new RoutingRule("anthropic", List.of("^claude-")),
                    new RoutingRule("ollama",    List.of("^llama", "^mistral", "^phi", "^gemma"))),
            "openai",
            Map.of(
                    "chat-smart", new ModelGroup("weighted-random", List.of(
                            new Candidate("openai", "gpt-4o-mini", 1),
                            new Candidate("anthropic", "claude-haiku-4-5", 1))),
                    "economy", new ModelGroup("cost-based", List.of(
                            new Candidate("ollama", "llama3.3", 1),
                            new Candidate("openai", "gpt-4o-mini", 1))),
                    "frontier", new ModelGroup("latency-based", List.of(
                            new Candidate("openai", "gpt-5.5", 1),
                            new Candidate("anthropic", "opus-4.8", 1)))));

    private static final PricingProperties PRICING = new PricingProperties(Map.of(
            "gpt-4o",            rate(), "gpt-4o-mini", rate(), "claude-haiku-4-5", rate(),
            "claude-sonnet-4-5", rate(), "gpt-5.5",     rate(), "opus-4.8",         rate(),
            "llama3.3",          rate()));

    private static final ModelAliasProperties ALIASES = new ModelAliasProperties(Map.of(
            "claude-3-haiku-20240307",   "claude-haiku-4-5",
            "claude-3-5-sonnet-20241022", "claude-sonnet-4-5",
            "gpt-4",                     "gpt-4o",
            "gpt-4-turbo",               "gpt-4o",
            "claude-haiku",              "claude-haiku-4-5"));

    private static ModelRate rate() {
        return new ModelRate(new BigDecimal("0.001"), new BigDecimal("0.002"));
    }

    private static final RouterStrategy RULES = TestRegistries.rulesRouter(ROUTING);

    /** Base resolver: no default tier, all optional rungs disabled. */
    private static ModelResolver resolver(String defaultTier) {
        return resolver(defaultTier, false, 5, false);
    }

    private static ModelResolver resolver(String defaultTier, boolean fuzzyEnabled) {
        return resolver(defaultTier, false, 5, fuzzyEnabled);
    }

    private static ModelResolver resolver(String defaultTier, boolean commonPrefix, int minShared, boolean fuzzy) {
        return new ModelResolver(TestRegistries.aliasResolver(ALIASES),
                TestRegistries.catalog(ROUTING, PRICING, ALIASES, new CatalogProperties(Map.of())),
                RULES, defaultTier, commonPrefix, minShared, fuzzy);
    }

    private static final ModelResolver RESOLVER = resolver("");            // no default tier, all rungs off
    private static final ModelResolver WITH_DEFAULT = resolver("economy"); // default tier = economy, rungs off

    // ── No model / blank input ──────────────────────────────────────────────────────────────────

    @Nested
    class NoModel {
        @ParameterizedTest
        @NullSource
        @EmptySource
        @ValueSource(strings = {" ", "   ", "\t", "\n", " \t\n ", " "})
        void absentOrBlankWithoutDefaultTierIsBlank(String input) {
            Resolution r = RESOLVER.resolve(input);
            assertThat(r.reason()).isEqualTo(Reason.BLANK);
            assertThat(r.preferredProvider()).isNull();
        }

        @ParameterizedTest
        @NullSource
        @EmptySource
        @ValueSource(strings = {" ", "   ", "\t", "\n", " \t\n "})
        void absentOrBlankWithDefaultTierEntersIt(String input) {
            Resolution r = WITH_DEFAULT.resolve(input);
            assertThat(r.model()).isEqualTo("economy");
            assertThat(r.reason()).isEqualTo(Reason.DEFAULT);
            assertThat(r.preferredProvider()).isNull();   // no model → no family to prefer
            assertThat(r.rewritten()).isTrue();
        }
    }

    // ── Exact: known model or group used as-is ──────────────────────────────────────────────────

    @Nested
    class Exact {
        @ParameterizedTest
        @ValueSource(strings = {"gpt-4o-mini", "claude-haiku-4-5", "llama3.3", "gpt-5.5", "opus-4.8",
                "gpt-4o", "claude-sonnet-4-5"})
        void knownModelsAreExactAndUnchanged(String model) {
            Resolution r = RESOLVER.resolve(model);
            assertThat(r.model()).isEqualTo(model);
            assertThat(r.reason()).isEqualTo(Reason.EXACT);
            assertThat(r.rewritten()).isFalse();
            assertThat(r.preferredProvider()).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"chat-smart", "economy", "frontier"})
        void groupNamesAreExact(String group) {
            Resolution r = RESOLVER.resolve(group);
            assertThat(r.model()).isEqualTo(group);
            assertThat(r.reason()).isEqualTo(Reason.EXACT);
        }
    }

    // ── Alias: deprecated / short ids → canonical ───────────────────────────────────────────────

    @Nested
    class Alias {
        @ParameterizedTest
        @CsvSource({
                "claude-3-haiku-20240307,    claude-haiku-4-5",
                "claude-3-5-sonnet-20241022, claude-sonnet-4-5",
                "gpt-4,                      gpt-4o",
                "gpt-4-turbo,                gpt-4o",
                "claude-haiku,               claude-haiku-4-5"})
        void aliasesResolveToCanonicalAndEchoTheOriginal(String input, String expected) {
            Resolution r = RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo(expected);
            assertThat(r.reason()).isEqualTo(Reason.ALIAS);
            assertThat(r.original()).isEqualTo(input);
            assertThat(r.rewritten()).isTrue();
            assertThat(r.preferredProvider()).isNull();
        }
    }

    // ── Prefix: versioned ids → the known model they extend ─────────────────────────────────────

    @Nested
    class PrefixVersioning {
        @ParameterizedTest
        @CsvSource({
                "claude-haiku-4-5-6,          claude-haiku-4-5",
                "claude-haiku-4-5-20250101,   claude-haiku-4-5",
                "gpt-4o-2024-05-13,           gpt-4o",
                "gpt-4o-mini-2024-07-18,      gpt-4o-mini",
                "gpt-5.5.1,                   gpt-5.5",
                "claude-sonnet-4-5-20250101,  claude-sonnet-4-5",
                "opus-4.8-2026,               opus-4.8"})
        void versionedSuffixesResolveByPrefix(String input, String expected) {
            Resolution r = RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo(expected);
            assertThat(r.reason()).isEqualTo(Reason.PREFIX);
            assertThat(r.original()).isEqualTo(input);
        }

        @ParameterizedTest
        @ValueSource(strings = {"gpt-4o-turbo", "gpt-4o-minii", "claude-haiku-4-5x", "gpt-4omini",
                "gpt-4o-pro", "claude-haiku-instant"})
        void nonVersionSuffixesAreNotPrefixMatches(String input) {
            // -turbo/-pro/-instant (alpha) and typos are NOT versions → never a wrong family swap.
            assertThat(RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }
    }

    // ── Unknown + default-tier (cost-mode entry) ────────────────────────────────────────────────

    @Nested
    class UnknownWithDefaultTier {
        @ParameterizedTest
        @CsvSource({
                "gpt-9-ultra,     openai",
                "o1-preview-9000, openai",
                "chatgpt-9,       openai",
                "claude-99-omega, anthropic",
                "llama-99,        ollama",
                "mistral-large-3, ollama",
                "phi-99,          ollama",
                "gemma-99,        ollama",
                "totally-random,  openai"})   // unmatched → default provider
        void unknownEntersDefaultTierWithFamilyPreference(String input, String expectedFamily) {
            Resolution r = WITH_DEFAULT.resolve(input);
            assertThat(r.model()).isEqualTo("economy");
            assertThat(r.reason()).isEqualTo(Reason.DEFAULT);
            assertThat(r.preferredProvider()).isEqualTo(expectedFamily);
            assertThat(r.original()).isEqualTo(input);
            assertThat(r.rewritten()).isTrue();
        }
    }

    // ── Unknown + no default-tier (passthrough) ─────────────────────────────────────────────────

    @Nested
    class UnknownWithoutDefaultTier {
        @ParameterizedTest
        @ValueSource(strings = {"gpt-9-ultra", "totally-random", "gpt-4o-turbo", "claude-99", "xyz-1"})
        void unknownPassesThroughUnchanged(String input) {
            Resolution r = RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo(input);
            assertThat(r.reason()).isEqualTo(Reason.PASSTHROUGH);
            assertThat(r.rewritten()).isFalse();
            assertThat(r.preferredProvider()).isNull();   // concreteRoute already routes to the family primary
        }
    }

    // ── Whitespace tolerance + case sensitivity ─────────────────────────────────────────────────

    @Nested
    class EdgeCases {
        @ParameterizedTest
        @ValueSource(strings = {" gpt-4o-mini ", "\tgpt-4o-mini", "gpt-4o-mini\n", "  gpt-4o-mini  "})
        void surroundingWhitespaceIsStrippedForKnownModels(String input) {
            Resolution r = RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
            assertThat(r.reason()).isEqualTo(Reason.EXACT);
        }

        @Test
        void whitespaceAroundAnAliasStillResolvesAndEchoesTheStrippedOriginal() {
            Resolution r = RESOLVER.resolve("  gpt-4  ");
            assertThat(r.model()).isEqualTo("gpt-4o");
            assertThat(r.reason()).isEqualTo(Reason.ALIAS);
            assertThat(r.original()).isEqualTo("gpt-4");
        }

        @ParameterizedTest
        @ValueSource(strings = {"GPT-4O-MINI", "Gpt-4o-Mini", "CLAUDE-HAIKU-4-5"})
        void resolutionIsCaseSensitive(String input) {
            // Model ids are case-sensitive (OpenAI convention); a wrong case is unknown, not the model.
            assertThat(RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }

        @Test
        void aMisconfiguredDefaultTierIsIgnored() {
            ModelResolver bad = resolver("nonexistent-tier");
            assertThat(bad.resolve("gpt-9-ultra").reason()).isEqualTo(Reason.PASSTHROUGH);  // falls back
            assertThat(bad.resolve("").reason()).isEqualTo(Reason.BLANK);                   // not DEFAULT
        }

        @Test
        void aDefaultTierPointingAtAKnownModelIsAccepted() {
            ModelResolver m = resolver("gpt-4o-mini");
            Resolution r = m.resolve("gpt-9-ultra");
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
            assertThat(r.reason()).isEqualTo(Reason.DEFAULT);
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "  ", "gpt-4o-mini", "gpt-9-ultra", "claude-3-haiku-20240307",
                "claude-haiku-4-5-6", "---", "::::", "a", "gpt-", "你好", "model with spaces",
                "🚀", "GPT-4O-MINI", " \t "})
        void neverThrowsForAnyInput(String input) {
            assertThatCode(() -> RESOLVER.resolve(input)).doesNotThrowAnyException();
            assertThatCode(() -> WITH_DEFAULT.resolve(input)).doesNotThrowAnyException();
            assertThat(RESOLVER.resolve(input)).isNotNull();
            assertThat(RESOLVER.resolve(input).reason()).isNotNull();
        }
    }

    // ── FamilyPrefix: opt-in longest-common-prefix match ────────────────────────────────────────

    @Nested
    class FamilyPrefix {
        private static final ModelResolver FAMILY = resolver("", true, 5, false);             // common-prefix on, min=5
        private static final ModelResolver FAMILY_WITH_DEFAULT = resolver("economy", true, 5, false);
        private static final ModelResolver FAMILY_MIN8 = resolver("", true, 8, false);        // tighter threshold

        @ParameterizedTest
        @CsvSource({
                "gpt-4-mini-2024-07-18, gpt-4o-mini",  // shares 'gpt-4' (5 chars) → longer model wins
                "gpt-4-turbo-preview,   gpt-4o-mini",  // shares 'gpt-4' (5 chars) → longer model wins
                "gpt-4o-turbo,          gpt-4o-mini",  // shares 'gpt-4o-' (7 chars) → gpt-4o-mini wins
                "gpt-4o-pro,            gpt-4o-mini",  // shares 'gpt-4o-' (7 chars)
                "claude-haiku-instant,  claude-haiku-4-5",  // shares 'claude-haiku-' (13 chars)
                "gpt-4o-minii,          gpt-4o-mini",  // shares 'gpt-4o-mini' (11 chars) — also fuzzy candidate
        })
        void nearFamilyInputsResolveToClosestKnownModel(String input, String expected) {
            Resolution r = FAMILY.resolve(input);
            assertThat(r.model()).isEqualTo(expected);
            assertThat(r.reason()).isEqualTo(Reason.FAMILY);
            assertThat(r.original()).isEqualTo(input);
            assertThat(r.rewritten()).isTrue();
            assertThat(r.preferredProvider()).isNull();  // exact model known; no soft family hint
        }

        @Test
        void originalUserCaseGpt4MiniWithDateSuffix() {
            Resolution r = FAMILY.resolve("gpt-4-mini-2024-07-18");
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
            assertThat(r.reason()).isEqualTo(Reason.FAMILY);
        }

        @ParameterizedTest
        @ValueSource(strings = {"gpt-4-mini-2024-07-18", "gpt-4o-turbo", "claude-haiku-instant"})
        void commonPrefixIsPassthroughWhenDisabled(String input) {
            // RESOLVER has common-prefix=false; near-family inputs must not silently redirect.
            assertThat(RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }

        @Test
        void tighterMinSharedPrefixExcludesWeakMatches() {
            // 'gpt-4-mini-2024' shares only 5 chars ('gpt-4') with gpt-4o-mini.
            // With min=8, that's below threshold → no FAMILY match.
            assertThat(FAMILY_MIN8.resolve("gpt-4-mini-2024-07-18").reason())
                    .isNotEqualTo(Reason.FAMILY);
        }

        @Test
        void longerModelWinsWhenTwoModelsShareSamePrefixLength() {
            // 'gpt-4-something' shares 'gpt-4' (5 chars) with BOTH gpt-4o (6 chars) and gpt-4o-mini (11 chars).
            // gpt-4o-mini comes first in longest-first iteration → wins.
            Resolution r = FAMILY.resolve("gpt-4-something");
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
        }

        @Test
        void familyRunsAfterExactSoKnownModelsAreNeverRerouted() {
            assertThat(FAMILY.resolve("gpt-4o-mini").reason()).isEqualTo(Reason.EXACT);
        }

        @Test
        void familyRunsAfterAliasSoAliasedNamesAreNeverRerouted() {
            assertThat(FAMILY.resolve("gpt-4-turbo").reason()).isEqualTo(Reason.ALIAS);
        }

        @Test
        void familyRunsAfterPrefixSoVersionedNamesAreNeverRerouted() {
            assertThat(FAMILY.resolve("gpt-4o-mini-2024-07-18").reason()).isEqualTo(Reason.PREFIX);
        }

        @Test
        void familyWinsOverDefaultTier() {
            // 'gpt-4-mini-2024' matches via FAMILY → should not fall to DEFAULT tier.
            Resolution r = FAMILY_WITH_DEFAULT.resolve("gpt-4-mini-2024-07-18");
            assertThat(r.reason()).isEqualTo(Reason.FAMILY);
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
        }

        @Test
        void noFamilyMatchFallsToDefaultTierWhenConfigured() {
            // 'zzz-unknown' shares nothing useful (< 5 chars) with any model → falls to DEFAULT.
            Resolution r = FAMILY_WITH_DEFAULT.resolve("zzz-unknown-model");
            assertThat(r.reason()).isEqualTo(Reason.DEFAULT);
        }

        @Test
        void groupNamesAreNeverReturnedByFamilyRung() {
            // 'economy-xl' shares 'economy' with the group name, but groups are not in the model set.
            Resolution r = FAMILY.resolve("economy-xl-model");
            assertThat(r.reason()).isNotEqualTo(Reason.FAMILY);
        }
    }

    // ── Fuzzy: opt-in typo correction (Levenshtein ≤ 2) ────────────────────────────────────────

    @Nested
    class Fuzzy {
        private static final ModelResolver FUZZY_RESOLVER = resolver("", false, 5, true);             // fuzzy on, no default tier
        private static final ModelResolver FUZZY_WITH_DEFAULT = resolver("economy", false, 5, true);  // fuzzy on + default tier

        @ParameterizedTest
        @ValueSource(strings = {"gpt-4o-minii", "claude-haiku-4.5", "lama3.3", "ggpt-4o-mini"})
        void typosArePassthroughWhenFuzzyIsDisabled(String input) {
            // RESOLVER has fuzzy=false; typos must not silently correct — operator has to opt in.
            assertThat(RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }

        @ParameterizedTest
        @CsvSource({
                "gpt-4o-minii,         gpt-4o-mini",       // 1 insert: extra 'i' at end
                "ggpt-4o-mini,         gpt-4o-mini",       // 1 insert: extra 'g' at start
                "gpt-4o-mni,           gpt-4o-mini",       // 1 delete: missing 'i' in 'mini'
                "claude-haiku-4.5,     claude-haiku-4-5",  // 1 substitution: '.' → '-'
                "claude-sonnet-4.5,    claude-sonnet-4-5", // 1 substitution: '.' → '-'
                "lama3.3,              llama3.3",           // 1 insert: missing leading 'l'
                "opus-4.88,            opus-4.8",           // 1 insert: extra '8'
                "claude-haiku-4--5,    claude-haiku-4-5"}) // 1 insert: extra '-'
        void singleEditTyposAreCorrectedWithFuzzyEnabled(String input, String expected) {
            Resolution r = FUZZY_RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo(expected);
            assertThat(r.reason()).isEqualTo(Reason.FUZZY);
            assertThat(r.original()).isEqualTo(input);
            assertThat(r.rewritten()).isTrue();
            assertThat(r.preferredProvider()).isNull(); // exact model known; no family soft-hint needed
        }

        @ParameterizedTest
        @CsvSource({
                "gpt-4o-minnii,        gpt-4o-mini",      // 2 inserts: extra 'n' + extra 'i'
                "claude-haiku-4..5,    claude-haiku-4-5"}) // 1 insert + 1 sub: '..' → '-'
        void twoEditTyposAreCorrectedWithFuzzyEnabled(String input, String expected) {
            Resolution r = FUZZY_RESOLVER.resolve(input);
            assertThat(r.model()).isEqualTo(expected);
            assertThat(r.reason()).isEqualTo(Reason.FUZZY);
            assertThat(r.original()).isEqualTo(input);
            assertThat(r.rewritten()).isTrue();
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "gpt-4o-miniiii",    // length diff 3 > 2 → no candidate within range
                "totally-unrelated", // nothing close
                "GPT-4O-MINI",       // wrong case: 8 substitutions >> 2
                "CLAUDE-HAIKU-4-5"}) // wrong case
        void inputsBeyondDistanceTwoAreNotCorrected(String input) {
            // With no default tier, falls through to PASSTHROUGH after fuzzy misses.
            assertThat(FUZZY_RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }

        @ParameterizedTest
        @ValueSource(strings = {"abc", "gpt", "xy-z", "a", "ll"})
        void inputsBelowMinimumLengthSkipFuzzy(String input) {
            // Too short to correct safely; with no default tier, falls through to PASSTHROUGH.
            assertThat(FUZZY_RESOLVER.resolve(input).reason()).isEqualTo(Reason.PASSTHROUGH);
        }

        @Test
        void fuzzyRunsAfterExactSoKnownModelsAreNeverRerouted() {
            // gpt-4o-mini is exact; fuzzy must not intercept it even when enabled.
            Resolution r = FUZZY_RESOLVER.resolve("gpt-4o-mini");
            assertThat(r.reason()).isEqualTo(Reason.EXACT);
            assertThat(r.rewritten()).isFalse();
        }

        @Test
        void fuzzyRunsAfterAliasSoAliasedNamesAreNeverRerouted() {
            Resolution r = FUZZY_RESOLVER.resolve("gpt-4-turbo");
            assertThat(r.reason()).isEqualTo(Reason.ALIAS);
            assertThat(r.model()).isEqualTo("gpt-4o");
        }

        @Test
        void fuzzyRunsAfterPrefixSoVersionedNamesAreNeverRerouted() {
            // gpt-4o-mini-2024-07-18 is a versioned variant → PREFIX, not FUZZY.
            Resolution r = FUZZY_RESOLVER.resolve("gpt-4o-mini-2024-07-18");
            assertThat(r.reason()).isEqualTo(Reason.PREFIX);
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
        }

        @Test
        void fuzzyWinsBetweenFuzzyAndDefaultTier() {
            // When a typo matches within 2 edits, FUZZY wins — don't fall to DEFAULT.
            Resolution r = FUZZY_WITH_DEFAULT.resolve("gpt-4o-minii");
            assertThat(r.reason()).isEqualTo(Reason.FUZZY);
            assertThat(r.model()).isEqualTo("gpt-4o-mini");
        }

        @Test
        void noFuzzyMatchFallsToDefaultTierWhenConfigured() {
            // 'gpt-4o-miniiii' is > 2 edits from any model → fuzzy misses → DEFAULT picks up.
            Resolution r = FUZZY_WITH_DEFAULT.resolve("gpt-4o-miniiii");
            assertThat(r.reason()).isEqualTo(Reason.DEFAULT);
            assertThat(r.model()).isEqualTo("economy");
        }

        @Test
        void groupNamesAreNeverReturnedByFuzzy() {
            // 'economy' is a group name, not a concrete model. The fuzzy rung must not return it.
            // 'economyy' (1 insert) would be closest to 'economy' if groups were candidates — verify it isn't.
            Resolution r = FUZZY_RESOLVER.resolve("economyy");
            assertThat(r.reason()).isNotEqualTo(Reason.FUZZY);  // group names excluded from fuzzy candidates
        }
    }
}
