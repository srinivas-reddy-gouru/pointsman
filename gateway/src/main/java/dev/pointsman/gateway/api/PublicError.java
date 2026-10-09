package dev.pointsman.gateway.api;

import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderErrorSummary;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * THE public rendering of a typed gateway error (batch 55, review 54 F2): the one place a {@link GatewayException}
 * becomes what a virtual-key holder receives, used by the synchronous handler and by the in-band SSE error event (which
 * serves both a stream that failed before its first byte and one that broke after the response committed).
 *
 * <p>Kept: the status (the caller sets it from the exception), the OpenAI type and typed code, the refused control's
 * {@code param}, and the upstream HTTP status as {@code details.upstream_status} - digits read by {@link
 * ProviderErrorSummary#upstreamStatus}, so parsing for it cannot copy text. Correlation is the {@code X-Request-ID}
 * response header, sent before the body on every path. Never sent: the provider's error body, credential fragments,
 * the provider's address and any cause message - the operator's record of those is the allowlisted log summary.
 */
public final class PublicError {

    private PublicError() { }

    public static Map<String, Object> envelope(GatewayException ex) {
        // publicMessage(), never getMessage(): three provider exceptions build their message by appending the
        // provider's error body, and a WebClient failure appends the provider's internal URL
        Map<String, Object> envelope = ErrorEnvelope.of(ex.publicMessage(), ex.getErrorType(),
                // R5: a refused control names its field where OpenAI's SDKs look for it
                ex instanceof UnsupportedRequestControlException u ? u.field() : null,
                ex.getCode());
        int upstream = ProviderErrorSummary.upstreamStatus(ex);
        if (upstream > 0) {
            detail(envelope, "upstream_status", upstream);
        }
        return envelope;
    }

    @SuppressWarnings("unchecked")
    static void detail(Map<String, Object> envelope, String key, Object value) {
        Map<String, Object> error = (Map<String, Object>) envelope.get("error");
        ((Map<String, Object>) error.computeIfAbsent("details", k -> new LinkedHashMap<String, Object>())).put(key, value);
    }
}
