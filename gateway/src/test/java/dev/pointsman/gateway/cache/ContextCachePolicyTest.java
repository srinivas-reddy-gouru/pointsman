package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode-resolution precedence (override → live Environment → default) and the recent-window tunable. */
class ContextCachePolicyTest {

    @Test
    void perRequestOverrideWins() {
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.context-mode", "summarize");
        assertThat(new ContextCachePolicy(env).effectiveMode(ContextMode.LAST_TURN))
                .isEqualTo(ContextMode.LAST_TURN);
    }

    @Test
    void liveEnvironmentValueUsedWhenNoOverride() {
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.context-mode", "recent-window");
        assertThat(new ContextCachePolicy(env).effectiveMode(null)).isEqualTo(ContextMode.RECENT_WINDOW);
    }

    @Test
    void defaultIsExactPrefixWhenUnsetOrUnknown() {
        assertThat(new ContextCachePolicy(new MockEnvironment()).effectiveMode(null))
                .isEqualTo(ContextMode.EXACT_PREFIX);
        MockEnvironment bad = new MockEnvironment().withProperty("pointsman.cache.context-mode", "nonsense");
        assertThat(new ContextCachePolicy(bad).effectiveMode(null)).isEqualTo(ContextMode.EXACT_PREFIX);
    }

    @Test
    void recentWindowTurnsDefaultsToFourAndReadsLiveOverride() {
        assertThat(new ContextCachePolicy(new MockEnvironment()).recentWindowTurns()).isEqualTo(4);
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.context.recent-window-turns", "2");
        assertThat(new ContextCachePolicy(env).recentWindowTurns()).isEqualTo(2);
    }
}
