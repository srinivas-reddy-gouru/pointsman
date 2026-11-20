package dev.pointsman.gateway.quality.auxiliary;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * The cost contract of ONE auxiliary attempt (review 07 R2, narrowed by review 10 C5). It is deliberately NARROW: an
 * attempt is admitted only in a supported form, and everything else is refused BEFORE anything is sent.
 *
 * <h2>The supported contract</h2>
 * <ul>
 *   <li><b>Adapter</b>: the provider's adapter type is one the operator declared bounded
 *       ({@code pointsman.quality.aux.bounded-adapters}, default {@code openai,openai_compatible}): an OpenAI-wire
 *       adapter whose usage is billed per prompt token and per completion token.</li>
 *   <li><b>Request form</b>: plain text chat - roles {@code system}, {@code user}, {@code assistant}, text content
 *       only; no tool definitions, tool choice, tool calls or tool results; no images, audio, output modalities,
 *       predicted output, web search or response format; {@code service_tier} absent, {@code auto} or
 *       {@code default}; not streaming. Each of those either adds billed input the bound does not see or changes the
 *       billing mode.</li>
 *   <li><b>Pricing</b>: the row declares per-1k input and output prices, and no cache-write price above its input
 *       price (a premium the bound would understate).</li>
 * </ul>
 *
 * <h2>The bound, and what it is not</h2>
 * Prompt tokens are estimated as the UTF-8 bytes of every billed field of the supported form (role, content, name) plus
 * an allowance per message and per request; completion tokens as the output cap written onto the outbound request,
 * times {@code n}. This is an upper bound ONLY under the stated assumption that the provider's tokenizer is byte-level
 * (never more than one token per byte) and its chat framing fits the allowance. It is NOT a universal hard limit: a
 * provider that violates the assumption is caught after the fact - the observed cost exceeds the admitted bound and
 * the operator account is fenced ({@code QualityAuxLedger}). The pricing identity the attempt was admitted at travels
 * with it ({@link Quote}), and its observed usage is priced with those same rates.
 */
public final class AuxBounds {

    /** Framing allowance per message (role and separators) and per request (reply priming). */
    static final long PER_MESSAGE = 16;
    static final long PER_REQUEST = 32;

    static final Set<String> TEXT_ROLES = Set.of("system", "user", "assistant");
    static final Set<String> FREE_TIERS = Set.of("auto", "default");
    public static final Set<String> DEFAULT_ADAPTERS = Set.of("openai", "openai_compatible");

    private AuxBounds() {
    }

    /**
     * The pricing identity and admitted bound of one attempt: the model and per-1k rates it was quoted at. Settlement
     * prices observed usage with THESE rates, so a registry edit between admission and settlement changes nothing.
     */
    public record Quote(String model, BigDecimal inputPer1k, BigDecimal outputPer1k, long boundMicros) {

        /** Observed usage priced at the captured rates; null when usage was not observed (cost stays unknown). */
        public Long actualMicros(Usage usage) {
            if (usage == null || Boolean.TRUE.equals(usage.estimated())) {
                return null;
            }
            BigDecimal usd = inputPer1k.multiply(BigDecimal.valueOf(usage.promptTokens()))
                    .add(outputPer1k.multiply(BigDecimal.valueOf(usage.completionTokens())))
                    .divide(BigDecimal.valueOf(1000));
            return usd.movePointRight(6).setScale(0, RoundingMode.CEILING).longValueExact();
        }
    }

    /** Either a quote or the reason the attempt is outside the supported contract (refused before sending). */
    public record Quoting(Quote quote, String unsupported) {
        static Quoting refuse(String why) {
            return new Quoting(null, why);
        }
    }

    /**
     * The adapter type serving {@code providerName}: its registry row's adapter type, or - for a code-backed adapter
     * bean with no row - the provider's own name. Either way it must appear in the declared bounded-adapter list.
     */
    public static String adapterOf(RegistrySnapshot snapshot, String providerName) {
        RegistrySnapshot.ProviderEntry p = snapshot == null || providerName == null || snapshot.providers() == null
                ? null : snapshot.providers().get(providerName);
        return p == null ? providerName : p.adapterType();
    }

    /**
     * The outbound request with its output cap made explicit on BOTH spellings: the tighter of the caller's caps,
     * else the row's maximum output; null when neither exists (unbounded - refuse before dispatch).
     */
    public static ChatCompletionRequest withEnforcedCap(ChatCompletionRequest request, RegistrySnapshot.ModelEntry entry) {
        Integer cap = request.maxTokens() != null && request.maxCompletionTokens() != null
                ? Integer.valueOf(Math.min(request.maxTokens(), request.maxCompletionTokens()))
                : request.maxTokens() != null ? request.maxTokens()
                : request.maxCompletionTokens() != null ? request.maxCompletionTokens()
                : entry == null ? null : entry.maxOutput();
        if (cap == null || cap <= 0) {
            return null;
        }
        ChatCompletionRequest capped = request.withMaxTokens(cap);
        return request.maxCompletionTokens() == null ? capped : capped.withMaxCompletionTokens(cap);
    }

    /** Quote {@code outbound} (already capped) for {@code entry} behind an adapter of type {@code adapter}. */
    public static Quoting quote(String adapter, Set<String> boundedAdapters, RegistrySnapshot.ModelEntry entry,
                                ChatCompletionRequest outbound) {
        if (outbound == null) {
            return Quoting.refuse("no output cap (neither the request nor the row declares one)");
        }
        if (adapter == null || !boundedAdapters.contains(adapter)) {
            return Quoting.refuse("adapter '" + adapter + "' is not declared bounded");
        }
        if (entry == null || entry.inputPer1k() == null || entry.outputPer1k() == null) {
            return Quoting.refuse("the model row is not priced per token");
        }
        if (entry.cacheWritePer1k() != null && entry.cacheWritePer1k().compareTo(entry.inputPer1k()) > 0) {
            return Quoting.refuse("the row's cache-write price exceeds its input price");
        }
        String form = unsupportedForm(outbound);
        if (form != null) {
            return Quoting.refuse(form);
        }
        long prompt = PER_REQUEST;
        for (ChatMessage m : outbound.messages()) {
            prompt += PER_MESSAGE + bytes(m.role()) + bytes(m.content()) + bytes(m.name());
        }
        long choices = outbound.n() == null || outbound.n() < 1 ? 1 : outbound.n();
        long completion = (long) outbound.maxTokens() * choices;
        BigDecimal usd = entry.inputPer1k().multiply(BigDecimal.valueOf(prompt))
                .add(entry.outputPer1k().multiply(BigDecimal.valueOf(completion)))
                .divide(BigDecimal.valueOf(1000));
        long bound = usd.movePointRight(6).setScale(0, RoundingMode.CEILING).longValueExact();
        return new Quoting(new Quote(entry.modelId(), entry.inputPer1k(), entry.outputPer1k(), bound), null);
    }

    /** Null when {@code r} is in the supported form; otherwise the first reason it is not. */
    static String unsupportedForm(ChatCompletionRequest r) {
        if (r.maxTokens() == null || r.maxTokens() <= 0) return "no output cap on the outbound request";
        if (Boolean.TRUE.equals(r.stream())) return "streaming";
        if (r.tools() != null && !r.tools().isEmpty()) return "tool definitions";
        if (r.toolChoice() != null) return "tool_choice";
        if (r.audio() != null || r.modalities() != null) return "audio or output modalities";
        if (r.prediction() != null) return "predicted output";
        if (r.webSearchOptions() != null) return "web search";
        if (r.responseFormat() != null) return "response_format";
        if (r.serviceTier() != null && !FREE_TIERS.contains(r.serviceTier())) return "service_tier " + r.serviceTier();
        if (r.messages() == null || r.messages().isEmpty()) return "no messages";
        for (ChatMessage m : r.messages()) {
            if (m.role() == null || !TEXT_ROLES.contains(m.role())) return "message role " + m.role();
            if (m.toolCalls() != null && !m.toolCalls().isEmpty()) return "tool-call history";
            if (m.toolCallId() != null) return "tool-result history";
            if (m.contentParts() != null && m.contentParts().stream().anyMatch(p -> !"text".equals(p.type()))) {
                return "non-text content";
            }
        }
        return null;
    }

    private static long bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }
}
