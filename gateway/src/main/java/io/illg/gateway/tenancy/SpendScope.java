package io.illg.gateway.tenancy;

import java.time.Instant;
import java.util.UUID;

/**
 * Identifies a budget dimension and the window over which its spend is measured: the unit a
 * {@link SpendCounter} caches and totals. The dimension keeps tenants isolated by construction — a
 * key/tenant/model's spend is keyed by its own id, never shared across tenants — and the
 * {@code windowStart} makes a new period a new key, which is what gives budgets their automatic reset.
 *
 * @param dimension   which axis the budget caps
 * @param value       the id within that axis ({@code keyId}/{@code tenantId}/{@code model}; {@code "*"} for instance)
 * @param windowStart the start of the current budget window (UTC); spend is summed from here
 */
public record SpendScope(Dimension dimension, String value, Instant windowStart) {

    public enum Dimension { KEY, TENANT, MODEL, INSTANCE }

    public static SpendScope key(UUID keyId, Instant windowStart) {
        return new SpendScope(Dimension.KEY, keyId.toString(), windowStart);
    }

    public static SpendScope tenant(UUID tenantId, Instant windowStart) {
        return new SpendScope(Dimension.TENANT, tenantId.toString(), windowStart);
    }

    public static SpendScope model(String model, Instant windowStart) {
        return new SpendScope(Dimension.MODEL, model, windowStart);
    }

    public static SpendScope instance(Instant windowStart) {
        return new SpendScope(Dimension.INSTANCE, "*", windowStart);
    }

    /**
     * A collision-free cache key. The dimension prefix prevents cross-axis collisions, and the
     * window-start epoch separates periods (so a rolled-over window is a fresh entry). The {@code value}
     * is used opaquely, so model names containing the separator are still safe.
     */
    public String cacheKey() {
        return dimension.name() + '|' + value + '|' + windowStart.toEpochMilli();
    }
}
