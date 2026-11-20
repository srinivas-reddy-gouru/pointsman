package dev.pointsman.gateway.exception;

/**
 * A recognised request control the gateway, or the adapter that would serve the request, cannot
 * honour (September 2026 review, G06, ruling R5). A 400 naming the field and the reason, never
 * a 200 with the field discarded; not retryable, because no other attempt at the same request
 * can make the field honourable.
 */
public class UnsupportedRequestControlException extends GatewayException {

    public static final String CODE = "unsupported_request_control";

    private final String field;

    public UnsupportedRequestControlException(String field, String reason) {
        super("Unsupported request control '" + field + "': " + reason,
                null, null, 400, "invalid_request_error", CODE, null);
        this.field = field;
    }

    /** The adapter's refusal: it has no way to send this field to its provider. */
    public static UnsupportedRequestControlException forAdapter(String field, String adapter) {
        return new UnsupportedRequestControlException(field,
                "the " + adapter + " adapter cannot forward it; remove it or route to an OpenAI-compatible model");
    }

    public String field() {
        return field;
    }

    @Override
    public boolean isRetryable() { return false; }
}
