package io.illg.gateway.ratelimit;

/**
 * Identifies one rate-limit counter, partitioned by {@code (scope, model, request_type)} so a cheap
 * embeddings flood can't drain the bucket an expensive chat path depends on (cost isolation).
 *
 * <p>{@code scope} is the <b>high-cardinality</b> id the counter belongs to (e.g. {@code "org=<uuid>"}
 * or {@code "user=<id>"} or {@code "global"}). Strategies that need more than one Redis key
 * (sliding-window) hash-tag by {@code scope} so the keys co-locate on one Cluster slot; never hash-tag
 * by a low-cardinality value (a status/tier) — that creates a hot slot.
 */
public record CounterKey(String scope, String model, String requestType) {

    /** The {@code scope:model:type} descriptor used to build the Redis key name. */
    public String descriptor() {
        return scope + ":" + model + ":" + requestType;
    }
}
