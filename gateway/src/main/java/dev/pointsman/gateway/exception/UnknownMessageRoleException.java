package dev.pointsman.gateway.exception;

/**
 * A message carried a role outside the vocabulary (September 2026 review, G07). A 400 naming the
 * role, refused at the door before admission like a malformed routing header: every adapter used
 * to demote an unknown role to {@code user} silently, which is how a {@code developer} turn spent
 * its life at the end user's priority without anyone noticing.
 */
public class UnknownMessageRoleException extends GatewayException {

    public UnknownMessageRoleException(String role, int index) {
        super("Unknown message role '" + role + "' at messages[" + index + "] - one of: "
                        + String.join(", ", dev.pointsman.gateway.api.MessageRoles.KNOWN) + ".",
                null, null, 400, "invalid_request_error", "unknown_role", null);
    }

    /**
     * The adapters' own guarantee, thrown from the role switch where no index is at hand. Typed
     * so it passes the adapters' {@code catch (GatewayException)} untouched instead of reaching
     * the provider exception mapper, which would report a caller's malformed message as the
     * provider's failure.
     */
    public UnknownMessageRoleException(String role) {
        super("Unknown message role '" + role + "' - one of: "
                        + String.join(", ", dev.pointsman.gateway.api.MessageRoles.KNOWN) + ".",
                null, null, 400, "invalid_request_error", "unknown_role", null);
    }

    /** A malformed request: no provider can make it well-formed, so no fallback hop. */
    @Override
    public boolean isRetryable() { return false; }
}
