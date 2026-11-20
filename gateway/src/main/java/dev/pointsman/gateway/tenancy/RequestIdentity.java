package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.observability.RequestCorrelationFilter;

import java.util.UUID;

/**
 * The identity a client request's usage row carries (V52): the gateway-minted {@code requestId}
 * that joins the row to its provider dispatches, and the caller's own correlation id for reference.
 *
 * <p>Read ONCE on the request thread and carried explicitly from there - on the routing capture, on
 * the admission, into the recorder - because the streaming settlement runs on a Reactor thread where
 * the request's thread-locals are empty, and the admission seam knows nothing about HTTP.
 *
 * @param requestId       minted by {@link RequestCorrelationFilter}; null outside a servlet request
 * @param clientRequestId the caller's accepted {@code X-Request-ID}, or null
 */
public record RequestIdentity(UUID requestId, String clientRequestId) {

    /** No servlet request in reach (unit callers, background writers). Rows stay unidentified. */
    public static final RequestIdentity NONE = new RequestIdentity(null, null);

    public static RequestIdentity of(jakarta.servlet.http.HttpServletRequest request) {
        if (request == null) {
            return NONE;
        }
        return new RequestIdentity(
                request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID) instanceof UUID id ? id : null,
                request.getAttribute(RequestCorrelationFilter.CLIENT_REQUEST_ID) instanceof String s ? s : null);
    }

    /** The current servlet request's identity. Request thread only: NONE on any other thread. */
    public static RequestIdentity current() {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        return attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                ? of(servlet.getRequest()) : NONE;
    }
}
