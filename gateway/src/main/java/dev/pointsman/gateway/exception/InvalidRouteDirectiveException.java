package dev.pointsman.gateway.exception;

/**
 * HTTP 400 — an unknown {@code X-Route-Mode} / {@code X-Route-Preference} value (REQ-S9-09):
 * the vocabularies are CLOSED enums and fail loudly — a silently ignored typo ("fastet") that
 * quietly routes "balanced" is worse than a 400 the developer sees immediately.
 *
 * <p>Rides the base-type mechanism (status + type + code on the subtype, through the one
 * handler — no named handler entry).
 */
public class InvalidRouteDirectiveException extends GatewayException {

    public InvalidRouteDirectiveException(String header, String value, String allowed, String code) {
        super("Unknown " + header + " '" + value + "' - one of: " + allowed + ".",
                null, null, 400, "invalid_request_error", code, null);
    }

    public static InvalidRouteDirectiveException mode(String value) {
        return new InvalidRouteDirectiveException("X-Route-Mode", value,
                "availability|consistency", ErrorCodes.INVALID_ROUTE_MODE);
    }

    public static InvalidRouteDirectiveException preference(String value) {
        return new InvalidRouteDirectiveException("X-Route-Preference", value,
                "fastest|cheapest|balanced", ErrorCodes.INVALID_ROUTE_PREFERENCE);
    }

    /** The menu here and {@code TaskTypeClassifier.HINT_VOCABULARY} are two lists that must agree;
     *  M-MENU-MATCHES-VOCABULARY walks the set against this string in both directions. */
    public static InvalidRouteDirectiveException taskType(String value) {
        return new InvalidRouteDirectiveException("X-Task-Type", value,
                "code|summarize|extract|chat|reasoning|knowledge", ErrorCodes.INVALID_TASK_TYPE);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
