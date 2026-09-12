package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.identity.EffectiveAllowSet;

/**
 * Whether an answer computed for SOME caller may be handed to THIS caller (September 2026 review,
 * slice 3, G01 and G03). Three optimisations reuse answers - exact replay (L1), semantic reuse
 * (L2) and execution sharing (single-flight) - and each has its own equivalence rule for the
 * REQUEST; none of those rules is an authorization rule, and the composite key they share
 * carries the organisation and the route but not the caller's allow set. A key allowed only one
 * member of a group therefore received another member's completion, with the served model in
 * the body and one upstream call. This is the check every replay and every share runs before
 * the answer leaves: the served model in the cached body (the registry id the router sent, see
 * {@code OpenAiDtoMapper.mapResponse}) must be in the current caller's effective allow set.
 *
 * <p>On refusal the caller is served a MISS and routed normally rather than refused: it asked for
 * something it is allowed, and the cache is an optimisation, not a second authorization
 * implementation. Ruled here for requirement 8.4: the cache scope stays organisation-wide, and
 * the served model is re-validated on every replay.
 */
public final class CacheReplayPolicy {

    private CacheReplayPolicy() { }

    /** True when {@code cached}'s served model is one this caller may use. A cached body with no
     *  model claim cannot be validated and is not replayed. */
    public static boolean permits(EffectiveAllowSet allowSet, ChatCompletionResponse cached) {
        if (cached == null || cached.model() == null) {
            return false;
        }
        if (allowSet == null) {
            return true;   // the legacy path with no identity resolved: nothing to validate against
        }
        return allowSet.contains(cached.model());
    }

    /** The share rule for a single-flight follower: the leader's answer must be one this follower
     *  may use AND one that fits the follower's own output cap. */
    public static boolean shareable(EffectiveAllowSet allowSet, ChatCompletionResponse leaders,
                                    Integer followerMaxTokens) {
        return permits(allowSet, leaders) && CacheService.servableForMaxTokens(leaders, followerMaxTokens);
    }
}
