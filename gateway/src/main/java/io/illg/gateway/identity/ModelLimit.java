package io.illg.gateway.identity;

/**
 * A per-model rate-limit override carried in {@link ApiKey#getModelLimits()} (the {@code model_limits}
 * JSONB column). Either field may be {@code null} (= no override for that dimension). At enforcement
 * time these bind the {@code (scope=key, model)} bucket, overriding the global {@code RateLimitProperties}
 * model sizing (confirmation C3).
 *
 * <p>A record so Jackson serialises it to/from the JSONB column with no extra mapping.
 */
public record ModelLimit(Integer rpm, Integer tpm) {
}
