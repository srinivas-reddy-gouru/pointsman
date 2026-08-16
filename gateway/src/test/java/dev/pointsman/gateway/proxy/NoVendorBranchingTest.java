package dev.pointsman.gateway.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE structural discipline rule of the generic adapter (design §9): quirks are a closed enum and
 * the adapter contains ZERO vendor-name branching — no {@code if (provider == "deepseek")}, ever.
 * This rule is the one thing standing between {@code OpenAiCompatibleProvider} and the LiteLLM
 * monolith, so it is enforced mechanically: no vendor name may appear ANYWHERE in the dynamic
 * adapter's source files. Onboarding a vendor (commit 4) is a database row; if it needs code that
 * trips this test, the answer is a new quirk flag or a code adapter (rung 5) — never a branch.
 *
 * <p>Deliberately permitted:
 * <ul>
 *   <li>{@code openai} — the PROTOCOL name (OpenAI-compatible is the wire dialect these classes
 *       speak; {@code OpenAiCompatibleProvider} is named after the protocol, not routed by it);</li>
 *   <li>{@code google} — the errorGrammar dialect VALUE (a grammar several vendors share, selected
 *       by quirk; the strategy itself lives outside these files and is never name-selected —
 *       {@code GoogleErrorGrammarStrategy.supports()} is always false, asserted in its own test).</li>
 * </ul>
 */
class NoVendorBranchingTest {

    /** The dynamic-adapter surface: every class that serves row-parameterized providers. */
    private static final List<String> DYNAMIC_ADAPTER_SOURCES = List.of(
            "proxy/OpenAiCompatibleProvider.java",
            "proxy/DynamicChatModelCache.java",
            "proxy/DynamicProviderFactory.java",
            "proxy/QuirkTransforms.java",
            "proxy/OpenAiDtoMapper.java",
            "proxy/ProviderProbe.java",
            "proxy/ReasoningWireCapture.java",
            "registry/QuirkSet.java");

    /**
     * Vendor names that must never appear — includes the four about to be onboarded as rows and
     * the gateway's own code-adapter names (the dynamic adapter may not special-case those either).
     */
    private static final List<String> VENDOR_NAMES = List.of(
            "deepseek", "grok", "groq", "gemini", "x.ai", "xai",
            "mistral", "together", "openrouter", "fireworks", "moonshot", "qwen",
            "perplexity", "zhipu", "anthropic", "ollama");

    @Test
    void theDynamicAdapterSourcesContainNoVendorName() throws IOException {
        Path base = Path.of("src/main/java/dev/pointsman/gateway");
        assertThat(base).as("test must run from the gateway module root").isDirectory();

        for (String file : DYNAMIC_ADAPTER_SOURCES) {
            String source = Files.readString(base.resolve(file)).toLowerCase(Locale.ROOT);
            for (String vendor : VENDOR_NAMES) {
                assertThat(source)
                        .as("%s must not mention vendor '%s' — a vendor difference is a quirk flag "
                                + "on its providers row or a code adapter, never a branch here", file, vendor)
                        .doesNotContain(vendor);
            }
        }
    }
}
