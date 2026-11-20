package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G01 (September 2026 review): a cached or shared answer is replayed only when THIS caller may use
 * the model in its body. Inverted from ReviewGatewayLaunchTest#cacheReplaysModelOutsideCurrentKeysAllowSet:
 * a key allowed only gpt-4o-mini asked a group whose entry was written by a key allowed gpt-4o,
 * and received gpt-4o's completion. The HTTP-level scene needs a routing group in a cache-enabled
 * context, which no existing context has and a new one is not booted for it (the estate's single
 * fork runs at the edge of its heap); the seam every replay path goes through is pinned here.
 */
class CacheReplayPolicyTest {

    private static ChatCompletionResponse servedBy(String model) {
        return new ChatCompletionResponse("x", "chat.completion", 0, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "answer"), "stop")),
                new Usage(10, 20, 30));
    }

    private static EffectiveAllowSet allowing(String... models) {
        Map<String, EffectiveAllowSet.AllowedModel> members = new java.util.LinkedHashMap<>();
        for (String m : models) {
            members.put(m, new EffectiveAllowSet.AllowedModel(m,
                    Set.of(EffectiveAllowSet.Provenance.Direct.INSTANCE), null));
        }
        return new EffectiveAllowSet(members, Set.of(), Map.of(), false);
    }

    @Test
    @DisplayName("G01: an entry served by a model outside this caller's allow set is not replayed")
    void aModelOutsideTheAllowSetIsNotReplayed() {
        assertThat(CacheReplayPolicy.permits(allowing("gpt-4o-mini"), servedBy("gpt-4o"))).isFalse();
        assertThat(CacheReplayPolicy.permits(allowing("gpt-4o", "gpt-4o-mini"), servedBy("gpt-4o"))).isTrue();
    }

    @Test
    @DisplayName("a fallback-served entry under a concrete model's key is validated on the model that SERVED")
    void aFallbackServedEntryIsValidatedOnTheServingModel() {
        // The request asked for gpt-4o and was cached under its key; the ladder served gpt-4o-mini.
        assertThat(CacheReplayPolicy.permits(allowing("gpt-4o"), servedBy("gpt-4o-mini"))).isFalse();
    }

    @Test
    @DisplayName("a body with no model claim cannot be validated and is not replayed")
    void anUnclaimedBodyIsNotReplayed() {
        assertThat(CacheReplayPolicy.permits(allowing("gpt-4o"), servedBy(null))).isFalse();
    }

    @Test
    @DisplayName("G03: a share is refused when the leader's answer is outside the allow set OR over the follower's cap")
    void aShareMustSatisfyBothTheAllowSetAndTheCap() {
        assertThat(CacheReplayPolicy.shareable(allowing("gpt-4o"), servedBy("gpt-4o"), 100)).isTrue();
        assertThat(CacheReplayPolicy.shareable(allowing("gpt-4o"), servedBy("gpt-4o"), 10))
                .as("an 80-token answer does not fit a cap of 10").isFalse();
        assertThat(CacheReplayPolicy.shareable(allowing("gpt-4o-mini"), servedBy("gpt-4o"), 100)).isFalse();
    }
}
