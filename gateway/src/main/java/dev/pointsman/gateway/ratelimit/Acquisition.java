package dev.pointsman.gateway.ratelimit;

import java.util.List;

/**
 * The receipt a {@link RateLimitStrategy#tryAcquire} returns: whether it acquired, the <b>exact Redis
 * key(s) it used at acquire time</b> (so a later {@link RateLimitStrategy#release} targets those keys
 * rather than recomputing them — the window-boundary fix), and the post-op <b>remaining</b> headroom the
 * script computed atomically (for the {@code X-RateLimit-Remaining-*} headers).
 *
 * @param allowed   whether the acquire succeeded (a denied acquire consumed nothing → nothing to release)
 * @param keys      the acquire-time Redis key(s) the release must target
 * @param cost      the units consumed (to refund / decrement)
 * @param capacity  token-bucket capacity for the capped refund ({@code 0} for the window strategies)
 * @param remaining post-op headroom left at this scope ({@code 0} when denied — the limit is spent)
 */
public record Acquisition(boolean allowed, List<String> keys, long cost, long capacity, long remaining) {

    /** A denied acquire — consumed nothing (release is a no-op) and no headroom remains. */
    public static final Acquisition DENIED = new Acquisition(false, List.of(), 0, 0, 0);

    public static Acquisition acquired(List<String> keys, long cost, long capacity, long remaining) {
        return new Acquisition(true, keys, cost, capacity, remaining);
    }
}
