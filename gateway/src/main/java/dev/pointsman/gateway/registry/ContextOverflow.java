package dev.pointsman.gateway.registry;

/**
 * What a provider does when a request's input plus its requested output exceeds the model's shared
 * context window (September 2026 review, the token-counting round). Declared per model row.
 *
 * <p><b>Why this is a row property and not an adapter property.</b> The same adapter serves models
 * of both kinds. Anthropic's own behaviour changed with Claude 4.5: newer models accept the
 * over-ask and stop generating at the boundary, earlier ones require a beta header to do so.
 * Inferring from the adapter would therefore be wrong for half the rows it covers, and wrong in
 * the direction that admits a request the provider will reject.
 *
 * <p><b>Why NULL reads as REFUSE.</b> Admitting an over-ask is only safe when something has
 * promised to truncate rather than error. An operator who has not said so has not promised it, and
 * the gateway has no way to find out except by sending the request and failing.
 */
public enum ContextOverflow {

    /**
     * The provider rejects the request outright. The assumption when a row says nothing, and the
     * documented behaviour of the OpenAI-compatible APIs, which additionally enforce a separate
     * maximum-input ceiling below the window on some models.
     */
    REFUSE,

    /**
     * The provider accepts the request and stops generating when the window is reached. Claude 4.5
     * and later do this, reporting their own stop reason rather than an error, which the gateway
     * must translate so a caller sees the truncation it is used to seeing.
     */
    TRUNCATE
}
