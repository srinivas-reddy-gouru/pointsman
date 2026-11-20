package dev.pointsman.gateway.routing;

import java.util.Locale;

/**
 * Caller intent for the smart-routing path: how to balance cost vs quality when no
 * model is explicitly specified. Callers set {@code X-Routing-Mode} to override the
 * gateway's inferred mode; operators configure a tier for each mode in {@code routing.yml}.
 */
public enum RoutingMode {

    /** Cheapest capable model. Default: {@code pointsman.routing.default-tier}. */
    COST,

    /** Balance cost and quality. Default: {@code pointsman.routing.balanced-tier} → falls back to COST tier. */
    BALANCED,

    /** Best available model regardless of cost. Default: {@code pointsman.routing.quality-tier} → falls back to BALANCED → COST. */
    QUALITY;

    /**
     * Parses the {@code X-Routing-Mode} header value. Returns {@code null} for absent or
     * unrecognised values so the caller can fall back to the inferred mode.
     */
    public static RoutingMode parse(String s) {
        if (s == null || s.isBlank()) return null;
        return switch (s.strip().toLowerCase(Locale.ROOT)) {
            case "cost"     -> COST;
            case "balanced" -> BALANCED;
            case "quality"  -> QUALITY;
            default         -> null;
        };
    }
}
