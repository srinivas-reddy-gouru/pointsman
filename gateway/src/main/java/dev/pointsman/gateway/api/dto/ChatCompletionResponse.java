package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Gateway non-streaming response body for {@code POST /v1/chat/completions}.
 *
 * <p>Follows the OpenAI wire format regardless of which upstream provider
 * (OpenAI, Anthropic, Ollama) handled the request. Clients always receive a
 * consistent shape — provider-specific response fields are mapped and discarded
 * by the provider adapters before this object is constructed.
 *
 * <ul>
 *   <li>{@code object} is always {@code "chat.completion"}</li>
 *   <li>{@code created} is epoch-seconds (UTC)</li>
 *   <li>{@code usage} may be {@code null} for providers that do not return token counts (e.g. Ollama)</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatCompletionResponse(
    String id,
    String object,
    long created,
    String model,
    List<ChatChoice> choices,
    Usage usage,

    /**
     * OpenAI {@code service_tier} — the tier the provider ACTUALLY served (REQ-S9-08),
     * provider-reported; {@code null} when the provider/model doesn't support tiers (then
     * omitted from the JSON). Never a routing input.
     */
    @com.fasterxml.jackson.annotation.JsonProperty("service_tier")
    String serviceTier,

    /**
     * GR-2 (Ruling G-A): the opt-in {@code guardrail_results} body extension — set ONLY by the
     * controller at the very end of the sync path, when {@code pointsman.guardrails.expose-results-in-body}
     * is on and there is something to say. {@code null} (the default everywhere else — adapters,
     * cache, streaming) → omitted from the JSON, so the wire shape is byte-identical to pre-GR-2
     * unless the operator opts in. Names and counts only, never content.
     */
    @com.fasterxml.jackson.annotation.JsonProperty("guardrail_results")
    GuardrailResults guardrailResults,

    /**
     * The CONCRETE model the provider's own response named - the aliasing-disclosure carrier
     * (four of five vendors serve a different concrete model than requested; verified live:
     * deepseek-chat as deepseek-v4-flash, gpt-4o-mini as gpt-4o-mini-2024-07-18, ...).
     * {@code @JsonIgnore} because the RULING is header-not-body: the body's {@code model} stays
     * the request-side value (the works-unchanged promise is most load-bearing there - a client
     * matching response.model against what it sent must not break), and the controller emits
     * this as {@code X-Provider-Model} at the serve seam. Never serialized, so cached bodies and
     * the wire shape are byte-identical to before.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    String providerModel
) {
    /** Pre-slice-② shape (existing adapters/tests): no service tier. */
    public ChatCompletionResponse(String id, String object, long created, String model,
                                  List<ChatChoice> choices, Usage usage) {
        this(id, object, created, model, choices, usage, null, null, null);
    }

    /** Pre-GR-2 shape (service tier, no guardrail results). */
    public ChatCompletionResponse(String id, String object, long created, String model,
                                  List<ChatChoice> choices, Usage usage, String serviceTier) {
        this(id, object, created, model, choices, usage, serviceTier, null, null);
    }

    /** Pre-disclosure canonical (guardrail results, no provider model) - existing callers. */
    public ChatCompletionResponse(String id, String object, long created, String model,
                                  List<ChatChoice> choices, Usage usage, String serviceTier,
                                  GuardrailResults guardrailResults) {
        this(id, object, created, model, choices, usage, serviceTier, guardrailResults, null);
    }

    public ChatCompletionResponse withUsage(Usage value) {
        return new ChatCompletionResponse(id, object, created, model, choices, value,
                serviceTier, guardrailResults, providerModel);
    }

    /** The same response carrying the provider's concrete model (set once by the mapper). */
    public ChatCompletionResponse withProviderModel(String concreteModel) {
        return new ChatCompletionResponse(id, object, created, model, choices, usage,
                serviceTier, guardrailResults, concreteModel);
    }

    /** A copy carrying the guardrail disclosure (the controller's end-of-request augmentation). */
    public ChatCompletionResponse withGuardrailResults(GuardrailResults results) {
        return new ChatCompletionResponse(id, object, created, model, choices, usage, serviceTier,
                results, providerModel);
    }

    /** Step 0 (guardrails v0.2): a copy with the choices replaced, every other component verbatim —
     *  the ONE way a mutator/redactor rebuilds a response. The 6-arg positional rebuild is how
     *  {@code service_tier} silently dropped on output redaction; a new component is preserved here
     *  by construction, not by every mutator remembering it. */
    public ChatCompletionResponse withChoices(List<ChatChoice> newChoices) {
        return new ChatCompletionResponse(id, object, created, model, newChoices, usage, serviceTier,
                guardrailResults, providerModel);
    }
}
