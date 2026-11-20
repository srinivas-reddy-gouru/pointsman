package dev.pointsman.gateway.ratelimit;

/**
 * Identifies one rate-limit counter. {@code scope} is the <b>high-cardinality</b> id the counter
 * belongs to (e.g. {@code "org=<uuid>"} or {@code "user=<id>"} or {@code "global"}). Strategies
 * that need more than one Redis key (sliding-window) hash-tag by {@code scope} so the keys
 * co-locate on one Cluster slot; never hash-tag by a low-cardinality value (a status/tier) — that
 * creates a hot slot.
 *
 * <h2>The two qualifier slots are {@link #UNQUALIFIED} today, and that is the fix, not a gap</h2>
 * These slots used to carry the request's model and request type implicitly, partitioning EVERY
 * limit per (model, type) — which silently multiplied each configured cap by the number of models
 * and types in play. An unqualified limit now counts everything at its scope on ONE counter, the
 * way budget always has ({@code scope:-:-} on the wire). The slots REMAIN because the limits
 * redesign makes them deliberate qualifiers: a rule that names a model fills the slot on purpose,
 * for that rule only. See {@code dev.pointsman.gateway.core.limit.LimitResolver} ({@code count_by}
 * resolution) for the full ruling.
 */
public record CounterKey(String scope, String model, String requestType) {

    /** The slot value of an unqualified limit — ONE counter for the whole scope. The single
     *  statement of this value: budget's total keying references it too. */
    public static final String UNQUALIFIED = "-";

    /** The {@code scope:model:type} descriptor used to build the Redis key name. */
    public String descriptor() {
        return scope + ":" + model + ":" + requestType;
    }
}
