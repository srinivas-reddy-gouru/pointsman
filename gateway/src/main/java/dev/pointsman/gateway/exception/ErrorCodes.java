package dev.pointsman.gateway.exception;

/**
 * The one registry of machine-readable {@code error.code} strings â the fourth field of the OpenAI
 * error envelope {@code {"error": {message, type, param, code}}} and the place SDK retry/
 * classification layers key their behavior off.
 *
 * <p>These are <b>stable contract strings</b>: clients pattern-match on them, so renaming one is a
 * breaking API change. Every typed exception declares its code here (or emits {@code null} when no
 * sub-classification applies â the field is always present in the envelope either way). New provider
 * strategies (Grok, DeepSeek, Gemini, Kimi) map into this same registry rather than inventing
 * per-provider strings.
 */
public final class ErrorCodes {

    /** Spend could not be verified during a counter-store outage under failure-mode=deny (G10). */
    public static final String ACCOUNTING_UNAVAILABLE        = "accounting_unavailable";
    public static final String BUDGET_UNVERIFIABLE          = "budget_unverifiable";
    /** A spend cap's counter is not trusted (lost, restarted, other generation) and is being recovered:
     *  refused whatever failure-mode says, because admitting would re-grant spend (budget recovery 4.6). */
    public static final String BUDGET_RECOVERING            = "budget_recovering";
    /** The gateway's own database was unavailable (unreachable, no connection, statement deadline):
     *  a retryable outage, distinct from a provider failure and from a defect. */
    public static final String DATABASE_UNAVAILABLE         = "database_unavailable";

    /** Prompt exceeds the model's context window â OpenAI's canonical code, kept verbatim. */
    public static final String CONTEXT_LENGTH_EXCEEDED     = "context_length_exceeded";
    public static final String PROVIDER_BILLING_EXHAUSTED   = "provider_billing_exhausted";
    public static final String MODEL_NOT_FOUND             = "model_not_found";
    public static final String RATE_LIMIT_EXCEEDED         = "rate_limit_exceeded";
    public static final String CONTENT_POLICY_VIOLATION    = "content_policy_violation";
    public static final String BUDGET_EXCEEDED             = "budget_exceeded";
    /** Slice 3 (S4): the affordability/reserve ladder exhausted — no affordable model served. */
    public static final String BUDGET_EXHAUSTED            = "budget_exhausted";
    /** Upstream provider rejected the GATEWAY'S credential â operator config, not the client's key. */
    public static final String PROVIDER_AUTH_MISCONFIGURED = "provider_auth_misconfigured";
    /** The client's own virtual key failed at the gateway's auth filter. */
    public static final String INVALID_API_KEY             = "invalid_api_key";
    public static final String GUARDRAIL_VIOLATION         = "guardrail_violation";
    /** GR-1 (Ruling R): an ENFORCE guardrail could not RUN and failed closed — an operational,
     *  often-retryable condition, deliberately distinct from {@link #GUARDRAIL_VIOLATION} ("content
     *  blocked by policy", terminal). A caller must be able to tell them apart or they retry policy
     *  blocks forever and abandon transient outages. */
    public static final String GUARDRAIL_UNAVAILABLE       = "guardrail_unavailable";
    public static final String NOT_FOUND                   = "not_found";
    public static final String PROVIDER_TIMEOUT            = "provider_timeout";
    public static final String PROVIDER_UNAVAILABLE        = "provider_unavailable";
    public static final String MODEL_ACCESS_DENIED         = "model_access_denied";
    /** The gateway's global intake ceiling shed this request before any work was done. */
    public static final String OVERLOADED                  = "overloaded";
    /** Local tokenizer concurrency or bounded waiting capacity exhausted. */
    public static final String TOKENIZER_BUSY              = "tokenizer_busy";

    // ââ Pipeline Spine â  (S2/S3) â the spec's error identifiers, carried in `code` ââ
    /** Evident intent outside A\*: the name resolves to a real catalog model the key may not use. */
    public static final String MODEL_NOT_ALLOWED            = "model_not_allowed";
    /** requires(r) exceeds every eligible model (or the one the caller named). */
    public static final String NO_CAPABLE_MODEL_ALLOWED     = "no_capable_model_allowed";
    /** Strict resolution modes only: the name resolved to nothing and blank-collapse is off. */
    public static final String MODEL_UNRESOLVABLE           = "model_unresolvable";
    /** No model in the request, and pointsman.resolution.omitted-model is refuse (fail fast). */
    public static final String MODEL_REQUIRED               = "model_required";
    /** A_eff = â by intersection â disjoint scope levels (admin misconfiguration). */
    public static final String ALLOWLIST_INTERSECTION_EMPTY = "allowlist_intersection_empty";
    /** A_eff non-empty but every effective entry RETIRED with no applicable successor. */
    public static final String ALL_ALLOWED_MODELS_RETIRED   = "all_allowed_models_retired";
    /** Gate 2 fired: a routing bug escaped Gate 1 â surfaced, never silently recovered (inv. 8). */
    public static final String INVARIANT_BREACH             = "invariant_breach";

    // ── Slice ② (S9/S10): fallback ladder + route directives ──
    public static final String INVALID_ROUTE_MODE           = "invalid_route_mode";
    public static final String INVALID_ROUTE_PREFERENCE     = "invalid_route_preference";
    public static final String INVALID_TASK_TYPE            = "invalid_task_type";
    public static final String ALL_ALLOWED_MODELS_UNAVAILABLE = "all_allowed_models_unavailable";
    public static final String MODEL_UNAVAILABLE            = "model_unavailable";
    public static final String UPSTREAM_REJECTED            = "upstream_rejected";
    /** 502: a send left (or may have left) and its outcome is unknown - a reset, a timeout or an unreadable answer with
     *  no provider status. The provider may have received the request, so the gateway neither retried nor failed over. */
    public static final String UPSTREAM_OUTCOME_UNKNOWN     = "upstream_outcome_unknown";
    /** 503: a quality-guarded group has no policy, no profile, or no qualified or declared-baseline candidate
     *  that survived the existing filters. Never replaced by an unqualified pick (quality-guarded routing). */
    public static final String QUALITY_POLICY_UNAVAILABLE   = "quality_policy_unavailable";
    public static final String QUALITY_CASCADE_UNVERIFIED   = "quality_cascade_unverified";
    public static final String QUALITY_CASCADE_UNSUPPORTED  = "quality_cascade_unsupported";

    private ErrorCodes() { }
}
