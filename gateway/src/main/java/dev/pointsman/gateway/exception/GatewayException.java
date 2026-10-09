package dev.pointsman.gateway.exception;

/**
 * Base class for all typed provider exceptions in the Pointsman.
 *
 * <p>Design mirrors <a href="https://github.com/BerriAI/litellm/blob/main/litellm/exceptions.py">
 * LiteLLM's exception model</a>: every error that escapes a provider adapter is a typed
 * {@code GatewayException} carrying enough context for three consumers:
 * <ol>
 *   <li><b>Router</b> — {@link #isRetryable()} decides whether to try the next fallback provider.</li>
 *   <li><b>Exception handler</b> — {@link #getHttpStatus()} and {@link #getErrorType()} build the
 *       OpenAI-compatible error envelope returned to the caller.</li>
 *   <li><b>Metrics</b> — {@link #getProvider()} and {@link #getModel()} tags on Micrometer counters.</li>
 * </ol>
 *
 * <p><b>Hierarchy</b>
 * <pre>
 * GatewayException  (this class — abstract)
 *   ├── UpstreamAuthException         502  retryable      provider rejected the gateway's credential
 *   ├── RateLimitException            429  retryable      try next provider
 *   ├── ModelNotFoundException        404  retryable      other provider may have fallback model
 *   ├── ContextWindowExceededException 400  not-retryable  prompt too long — won't change
 *   ├── ContentPolicyException        400  not-retryable  content flagged
 *   ├── ProviderUnavailableException  503  retryable      provider down / overloaded
 *   ├── BadGatewayException           502  retryable      unexpected 5xx
 *   ├── ProviderTimeoutException      408  retryable      provider too slow
 *   └── InvalidRequestException       400  not-retryable  bad request parameters
 * </pre>
 */
public abstract class GatewayException extends RuntimeException {

    /** The provider that produced this error: {@code "openai"}, {@code "anthropic"}, {@code "ollama"}. */
    private final String provider;

    /** Model ID at the time of the error (may be the substituted fallback model, not the original). */
    private final String model;

    /**
     * HTTP status code to return to the calling client.
     * Follows the same semantics as LiteLLM and the OpenAI API.
     */
    private final int httpStatus;

    /**
     * OpenAI-compatible error type string, e.g. {@code "rate_limit_error"}, {@code "authentication_error"}.
     * Embedded in the {@code {"error": {"type": "..."}}} envelope.
     */
    private final String errorType;

    /**
     * Machine-readable sub-classification for the envelope's {@code code} field — one of
     * {@link ErrorCodes}, or {@code null} when no sub-classification applies (the field is still
     * emitted as JSON {@code null}, matching the OpenAI/LiteLLM four-field shape).
     */
    private final String code;

    protected GatewayException(
            String message,
            String provider,
            String model,
            int httpStatus,
            String errorType,
            Throwable cause) {
        this(message, provider, model, httpStatus, errorType, null, cause);
    }

    protected GatewayException(
            String message,
            String provider,
            String model,
            int httpStatus,
            String errorType,
            String code,
            Throwable cause) {
        super(message, cause);
        this.provider   = provider;
        this.model      = model;
        this.httpStatus = httpStatus;
        this.errorType  = errorType;
        this.code       = code;
    }

    // ── Accessors ──────────────────────────────────────────────────────────────

    public String getProvider()  { return provider;   }
    public String getModel()     { return model;       }
    public int    getHttpStatus(){ return httpStatus;  }
    public String getErrorType() { return errorType;   }
    public String getCode()      { return code;        }

    /**
     * Whether the {@link dev.pointsman.gateway.routing.ModelRouter} should attempt the next provider
     * in the fallback chain after this error.
     *
     * <p>Retryable: rate-limit, provider down, timeout, bad-gateway, model-not-found
     * (a different provider may offer the fallback model), upstream-auth (each provider
     * authenticates with its own credential — see {@link UpstreamAuthException}).
     *
     * <p>Non-retryable: bad request, context exceeded, content policy
     * (the same prompt will fail at every provider for the same reason).
     */
    public abstract boolean isRetryable();

    /**
     * The message as it may appear in a LOG: {@link #getMessage()} minus any text taken from the
     * cause chain. A provider exception's message carries the provider's error body (Spring AI:
     * {@code "HTTP 500 - <body>"}), which can echo the prompt or a credential (invariant 5), so the
     * subclasses that append their cause's message override this with their fixed text; the base
     * version also withholds any cause message found verbatim, so a future subclass that appends one
     * stays log-safe. The client-facing message ({@link #getMessage()}) is unchanged.
     */
    public String logSafeMessage() {
        String message = getMessage();
        if (message == null) {
            return null;
        }
        Throwable c = getCause();
        for (int depth = 0; c != null && depth < 6; depth++) {
            String text = c.getMessage();
            if (text != null && !text.isBlank() && message.contains(text)) {
                message = message.replace(text, WITHHELD);
            }
            if (c.getCause() == c) {
                break;
            }
            c = c.getCause();
        }
        return message;
    }

    /**
     * The message a CLIENT receives (batch 55, review 54 F2), rendered only by {@code api.PublicError} - the sync
     * handler and the in-band SSE event both. It is the {@link #logSafeMessage()}: the subclasses whose message
     * appends a cause's text (the provider's error body, a client's "400 Bad Request from POST http://host/...")
     * return their fixed text there, and for every other subclass the gateway-authored message is kept with any
     * cause message found in it withheld. {@link #getMessage()} still holds the full text for in-process diagnosis;
     * it reaches neither a log nor a client.
     */
    public String publicMessage() {
        return logSafeMessage();
    }

    /** What replaces upstream text in a {@link #logSafeMessage()}. */
    public static final String WITHHELD = "<upstream detail withheld>";

    /**
     * Log-safe: frameworks render an exception with {@code toString()} (Resilience4j's breaker
     * events, Spring MVC's "Resolved [...]"), so this prints {@link #logSafeMessage()}, never the
     * raw message.
     */
    @Override
    public String toString() {
        return String.format("%s[provider=%s, model=%s, status=%d]: %s",
                getClass().getSimpleName(), provider, model, httpStatus, logSafeMessage());
    }
}
