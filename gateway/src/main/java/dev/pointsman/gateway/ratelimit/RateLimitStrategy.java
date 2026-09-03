package dev.pointsman.gateway.ratelimit;

/**
 * A pluggable rate-limiting algorithm. Every implementation runs its read-decide-write as a single
 * atomic Lua script (via {@code RedisScriptExecutor}), so two concurrent requests can never both pass on
 * a stale read. Config selects the active strategy (via {@link RateLimitStrategyRegistry}); the
 * {@link LimitRuleEngine} orchestrator calls these (the {@code RateLimiter} it replaced is retired).
 *
 * <h2>{@link #tryAcquire} returns a receipt</h2>
 * It returns an {@link Acquisition} carrying the exact key(s) it used, so {@link #release} targets the
 * <b>acquire-time</b> key — never a key recomputed from a later {@code now} (which, across a window
 * boundary, would decrement the wrong window).
 *
 * <h2>{@link #release}</h2>
 * The inverse of a successful acquire, used to roll back when a later scope in the same request denies.
 * Per-strategy: token bucket is a capped <b>refund</b> ({@code tokens = min(capacity, tokens + cost)},
 * never a {@code DECR}); sliding / fixed window {@code DECR} the acquire-time counter. A release on a
 * denied {@link Acquisition} is a no-op (it acquired nothing).
 */
public interface RateLimitStrategy {

    /** Stable name used to select this strategy from config (e.g. {@code "token-bucket"}). */
    String name();

    /** Atomically try to consume {@code cost} units against {@code limit}; the receipt records the keys used. */
    Acquisition tryAcquire(CounterKey key, long cost, Limit limit);

    /** Roll back a prior acquire using its acquire-time keys (see the class note on per-strategy semantics). */
    void release(Acquisition acquisition);

    /**
     * Reconcile a prior acquire (an <em>estimate</em>) to the real cost: adjust the counter by
     * {@code (actualCost − acquisition.cost)} on the <b>acquire-time</b> key(s). A positive delta consumes
     * the extra; a negative delta refunds (capped at capacity for token bucket). No-op on a denied
     * {@link Acquisition}, a zero delta, or an expired key. Used by the estimate-before / reconcile-after
     * dimensions (TPM, budget); RPM never calls it.
     */
    void adjust(Acquisition acquisition, long actualCost);
}
