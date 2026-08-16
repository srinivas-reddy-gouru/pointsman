package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Lenient parsing of the {@code context-mode} config value / {@code X-Cache-Context-Mode} header. */
class ContextModeTest {

    @Test
    void parsesCanonicalTokens() {
        assertThat(ContextMode.parse("exact-prefix")).isEqualTo(ContextMode.EXACT_PREFIX);
        assertThat(ContextMode.parse("last-turn")).isEqualTo(ContextMode.LAST_TURN);
        assertThat(ContextMode.parse("recent-window")).isEqualTo(ContextMode.RECENT_WINDOW);
        assertThat(ContextMode.parse("summarize")).isEqualTo(ContextMode.SUMMARIZE);
        assertThat(ContextMode.parse("selective")).isEqualTo(ContextMode.SELECTIVE);
    }

    @Test
    void parsesIsCaseAndSeparatorInsensitiveWithAliases() {
        assertThat(ContextMode.parse("EXACT_PREFIX")).isEqualTo(ContextMode.EXACT_PREFIX);
        assertThat(ContextMode.parse(" last_content ")).isEqualTo(ContextMode.LAST_TURN);
        assertThat(ContextMode.parse("Window")).isEqualTo(ContextMode.RECENT_WINDOW);
        assertThat(ContextMode.parse("summarization")).isEqualTo(ContextMode.SUMMARIZE);
    }

    @Test
    void blankOrUnknownReturnsNull() {
        assertThat(ContextMode.parse(null)).isNull();
        assertThat(ContextMode.parse("")).isNull();
        assertThat(ContextMode.parse("nonsense")).isNull();
    }

    @Test
    void modelBackedFlag() {
        assertThat(ContextMode.SUMMARIZE.isModelBacked()).isTrue();
        assertThat(ContextMode.SELECTIVE.isModelBacked()).isTrue();
        assertThat(ContextMode.EXACT_PREFIX.isModelBacked()).isFalse();
        assertThat(ContextMode.LAST_TURN.isModelBacked()).isFalse();
        assertThat(ContextMode.RECENT_WINDOW.isModelBacked()).isFalse();
    }
}
