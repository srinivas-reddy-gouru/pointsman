package io.illg.gateway.exception;

/**
 * The one registry of machine-readable {@code error.code} strings — the fourth field of the OpenAI
 * error envelope {@code {"error": {message, type, param, code}}} and the place SDK retry/
 * classification layers key their behavior off.
 *
 * <p>These are <b>stable contract strings</b>: clients pattern-match on them, so renaming one is a
 * breaking API change. Every typed exception declares its code here (or emits {@code null} when no
 * sub-classification applies — the field is always present in the envelope either way). New provider
 * strategies (Grok, DeepSeek, Gemini, Kimi) map into this same registry rather than inventing
 * per-provider strings.
 */
public final class ErrorCodes {

    /** Prompt exceeds the model's context window — OpenAI's canonical code, kept verbatim. */
    public static final String CONTEXT_LENGTH_EXCEEDED     = "context_length_exceeded";
    public static final String MODEL_NOT_FOUND             = "model_not_found";
    public static final String RATE_LIMIT_EXCEEDED         = "rate_limit_exceeded";
    public static final String CONTENT_POLICY_VIOLATION    = "content_policy_violation";
    public static final String BUDGET_EXCEEDED             = "budget_exceeded";
    /** Upstream provider rejected the GATEWAY'S credential — operator config, not the client's key. */
    public static final String PROVIDER_AUTH_MISCONFIGURED = "provider_auth_misconfigured";
    /** The client's own virtual key failed at the gateway's auth filter. */
    public static final String INVALID_API_KEY             = "invalid_api_key";
    public static final String GUARDRAIL_VIOLATION         = "guardrail_violation";
    public static final String NOT_FOUND                   = "not_found";
    public static final String PROVIDER_TIMEOUT            = "provider_timeout";
    public static final String PROVIDER_UNAVAILABLE        = "provider_unavailable";
    public static final String MODEL_ACCESS_DENIED         = "model_access_denied";
    /** The gateway's global intake ceiling shed this request before any work was done. */
    public static final String OVERLOADED                  = "overloaded";

    private ErrorCodes() { }
}
